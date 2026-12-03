//! Group-chat identity logic, kept dependency-free (std + serde only) so it can be
//! unit-tested on the host without the Android/rustpush toolchain. `lib.rs` uses these
//! functions for the real FFI; `identity-tests/` compiles THIS SAME FILE and runs the
//! `#[cfg(test)]` suite below (`cargo test` there), so the tests exercise the shipped
//! source, not a copy.
//!
//! The core idea (see ABSINTHE/README + the multi-member group-identity bug): an iMessage group is
//! identified by Apple's stable group id — the plist `gid`, which rustpush surfaces as
//! `ConversationData.sender_guid` — NOT by its member set. We key group chats as
//! "iMessage;+;<gid>" and replay that gid (plus members + name) on every outbound so a
//! reply threads into the SAME conversation instead of forking a members-only one.

use std::collections::HashMap;

/// A group's replayable identity, stored per gid-keyed chat_guid and sent on every
/// outbound. Persisted (by `lib.rs`) to group_meta.json.
#[derive(Clone, Default, PartialEq, Debug, serde::Serialize, serde::Deserialize)]
pub struct GroupMeta {
    /// The OTHER participants as canon addresses ("+1…"/"email"), sorted + deduped.
    /// (My own handle is added by rustpush at send.) Mapped to rustpush handles via
    /// `to_handle` in `lib.rs` when building ConversationData.
    pub participants: Vec<String>,
    /// The group's display name (iMessage cv_name), if it has one.
    pub cv_name: Option<String>,
    /// Which service this conversation actually runs on, learned from inbound traffic.
    /// `Some(true)` = MMS/SMS relayed by the paired iPhone, `Some(false)` = iMessage,
    /// `None` = never observed (nothing has arrived here yet).
    ///
    /// A group is NOT automatically an iMessage group. A group thread carried over Text
    /// Message Forwarding arrives as IDS cmd 140 on topic `com.apple.private.alloy.sms`
    /// and its members may not be on iMessage at all — replying to it over iMessage
    /// reaches only the members who happen to have it, and the rest get silence.
    ///
    /// This is OpenBubbles' `Chat.isRpSms` (`lib/database/io/chat.dart`), which it sets
    /// at chat creation from the inbound service and reads back in
    /// `RustPushService.getService`. `Option` rather than `bool` so an existing
    /// group_meta.json — written before this field existed — reads back as "unknown"
    /// and gets corrected by the next inbound message, instead of silently claiming
    /// every pre-existing group is iMessage.
    #[serde(default)]
    pub is_sms: Option<bool>,
    /// Send time (ms) of the newest explicit rename (`Message::RenameMessage`) applied
    /// to [cv_name], so a stale rename can't win over a newer one. Apple re-sends its
    /// stored backlog on every APS connect, and the replay guard that drops already-seen
    /// messages is in-memory only, so after a relaunch an old rename comes down again —
    /// without this it would put back a name the group has since moved on from.
    #[serde(default)]
    pub name_changed_ms: Option<u64>,
}

/// Does a reply into this group have to go out as MMS/SMS? Only a conversation OBSERVED
/// to be SMS says yes: unknown means iMessage, which is both the old behaviour and the
/// right default for a group the user creates from the composer.
pub fn group_sends_sms(meta: Option<&GroupMeta>) -> bool {
    matches!(meta.and_then(|m| m.is_sms), Some(true))
}

/// The gid decision + members for a send, computed without touching global state.
/// `gid = Some(..)` means "use this real Apple group id"; `None` means the caller
/// should mint a random one (a legacy members-keyed guid that predates gid-keying).
#[derive(Clone, Default, PartialEq, Debug)]
pub struct SendIdentity {
    /// Canon member addresses to send to; empty when unknown (caller falls back).
    pub participant_addrs: Vec<String>,
    pub cv_name: Option<String>,
    pub gid: Option<String>,
}

/// Canonical handle key. MUST match the `canon` used everywhere else so a person's
/// inbound thread, outbound thread, and contact entry all key identically: scheme
/// stripped, email lowercased, phone reduced to "+<digits>" (a US 10-digit gets a +1).
pub fn canon(handle: &str) -> String {
    let s = handle.trim();
    let s = s
        .strip_prefix("tel:")
        .or_else(|| s.strip_prefix("mailto:"))
        .unwrap_or(s)
        .trim();
    if s.contains('@') {
        return s.to_lowercase();
    }
    let digits: String = s.chars().filter(|c| c.is_ascii_digit()).collect();
    if s.starts_with('+') {
        format!("+{digits}")
    } else if digits.len() == 10 {
        format!("+1{digits}")
    } else if digits.len() == 11 && digits.starts_with('1') {
        format!("+{digits}")
    } else if digits.is_empty() {
        s.to_lowercase()
    } else {
        format!("+{digits}")
    }
}

// ---------------------------------------------------------------------------------
// Relayed-SMS country-code repair
//
// rustpush's `normalize_sms_handle` builds E.164 out of a bare all-digit SMS handle by
// prefixing '+' and stopping there. When the carrier delivers a domestic text in
// NATIONAL format — which NANP carriers do — "5555550612" becomes "+5555550612", a
// different number in a different country. Inbound then keys to a room nobody else
// writes to, while the user's own outbound echoes arrive already qualified and key to
// "+1…", so every green thread splits in two and a reply sent from the wrong half goes
// to a number that does not exist.
//
// `canon` cannot undo it — its "10 bare digits get a +1" rule only fires on a handle
// with no '+' yet — and it must not try, because it is context-free and this repair
// needs to know which country the number was national to.
//
// KNOWN LIMITATION, accepted deliberately: by the time we see the handle, rustpush has
// already discarded whether the '+' was on the wire or manufactured, so "+5555550612"
// (a NANP number missing its country code) and "+4712345678" (a real Norwegian number)
// are the same ten digits to us. This repairs both, which means an inbound text to a
// US account from a country whose full E.164 is ten digits — Norway +47, Denmark +45,
// some Swedish and Belgian numbers — gets misrouted the same way this bug misroutes
// domestic ones. That trade is taken knowingly: the domestic case is constant for
// affected users and the foreign case is rare for this product's userbase. The
// information needed to do it exactly lives in rustpush's `from_raw`, which can see
// whether `h` arrived with a '+' — fix it there if this limitation ever bites.

/// True for a canon NANP number: "+1" followed by exactly ten digits.
pub fn is_nanp_e164(canon_handle: &str) -> bool {
    let Some(rest) = canon_handle.strip_prefix("+1") else { return false };
    rest.len() == 10 && rest.bytes().all(|b| b.is_ascii_digit())
}

/// Re-qualify a canon handle that arrived as '+' plus a bare national number.
///
/// Fires only when the account itself is NANP and the handle is '+' followed by exactly
/// ten digits in NANP shape (area and exchange codes start 2-9) — never a valid NANP
/// number, since those are '+1' plus ten. Everything else is returned untouched: emails,
/// short codes, already-qualified numbers, and every handle on a non-NANP account.
pub fn requalify_national(canon_handle: &str, my_canon: &str) -> String {
    if !is_nanp_e164(my_canon) {
        return canon_handle.to_string(); // no NANP account: no country to infer
    }
    let Some(digits) = canon_handle.strip_prefix('+') else { return canon_handle.to_string() };
    if digits.len() != 10 || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return canon_handle.to_string();
    }
    // NANP is NXX-NXX-XXXX: area and exchange codes never start with 0 or 1.
    let ok = |i: usize| matches!(digits.as_bytes()[i], b'2'..=b'9');
    if !ok(0) || !ok(3) {
        return canon_handle.to_string();
    }
    format!("+1{digits}")
}

/// A group chat guid from Apple's stable group id: "iMessage;+;<gid>" (gid trimmed +
/// lowercased so it keys identically however it's cased on the wire).
pub fn group_guid_for(gid: &str) -> String {
    format!("iMessage;+;{}", gid.trim().to_lowercase())
}

/// The identifier embedded in a group chat guid ("iMessage;+;<id>" → "<id>").
pub fn group_ident(chat_guid: &str) -> String {
    chat_guid.rsplit(';').next().unwrap_or(chat_guid).to_string()
}

/// True when a group guid is keyed by an Apple group id (a UUID — no comma) rather
/// than a legacy member set ("a,b,c"). Groups always have ≥2 members, so a members-
/// keyed identifier always contains a comma; a gid never does.
pub fn is_gid_keyed(chat_guid: &str) -> bool {
    let id = group_ident(chat_guid);
    !id.is_empty() && !id.contains(',')
}

/// Sorted-canon-members CSV — the reverse-index key for the members→gid map.
pub fn members_csv(members: &[String]) -> String {
    let mut v: Vec<String> = members.iter().map(|m| canon(m)).filter(|c| !c.is_empty()).collect();
    v.sort();
    v.dedup();
    v.join(",")
}

/// The stable chat guid for an INBOUND group conversation (pure; the caller records
/// meta separately). Prefers Apple's gid; falls back to the known gid thread for the
/// same members (a gid-less group MMS), then to a legacy members-keyed guid.
pub fn resolve_group_guid(
    gid: Option<&str>,
    counterparts: &[String],
    by_members: &HashMap<String, String>,
) -> String {
    match gid.map(str::trim).filter(|g| !g.is_empty()) {
        Some(g) => group_guid_for(g),
        None => {
            let key = members_csv(counterparts);
            by_members
                .get(&key)
                .cloned()
                .unwrap_or_else(|| format!("iMessage;+;{key}"))
        }
    }
}

/// The new GroupMeta after seeing a message (pure core of `remember_group_meta`).
/// Adopts a name when present and never clobbers a known name with a nameless message;
/// keeps known members when the message carries none (a sparse control/read sync).
pub fn updated_meta(prev: Option<&GroupMeta>, members: &[String], cv_name: &Option<String>) -> GroupMeta {
    let mut participants: Vec<String> =
        members.iter().map(|m| canon(m)).filter(|c| !c.is_empty()).collect();
    participants.sort();
    participants.dedup();
    GroupMeta {
        participants: if participants.is_empty() {
            prev.map(|e| e.participants.clone()).unwrap_or_default()
        } else {
            participants
        },
        cv_name: cv_name.clone().or_else(|| prev.and_then(|e| e.cv_name.clone())),
        // Carried, never derived here: the service is learned from the inbound
        // message's own type, which this function does not see. `lib.rs`'s
        // `remember_group_service` is the only writer.
        is_sms: prev.and_then(|e| e.is_sms),
        name_changed_ms: prev.and_then(|e| e.name_changed_ms),
    }
}

/// The new GroupMeta after an explicit rename (pure core of `lib.rs`'s rename arm), or
/// `None` when the rename is older than one already applied and must be ignored.
///
/// Unlike [updated_meta] this CAN clear the name: an empty `new_name` is how iMessage
/// says "Remove Name", and the group goes back to being titled by its members.
/// `sent_ms` of 0 (no timestamp) is always applied but never recorded as the high-water
/// mark, so it can't shadow a real one.
pub fn renamed_meta(
    prev: Option<&GroupMeta>,
    members: &[String],
    new_name: &str,
    sent_ms: u64,
) -> Option<GroupMeta> {
    let last = prev.and_then(|e| e.name_changed_ms).unwrap_or(0);
    if sent_ms > 0 && sent_ms < last {
        return None;
    }
    let mut meta = updated_meta(prev, members, &None);
    let name = new_name.trim();
    meta.cv_name = if name.is_empty() { None } else { Some(name.to_string()) };
    if sent_ms > 0 {
        meta.name_changed_ms = Some(sent_ms);
    }
    Some(meta)
}

/// What to put in an outbound ConversationData for a GROUP `chat` (pure core of
/// `conv_data_for`). Replays the stored gid + members + name; a legacy members-keyed
/// guid yields `gid = None` (caller mints a random one) and members parsed from the guid.
pub fn send_identity(chat: &str, meta: Option<&GroupMeta>) -> SendIdentity {
    let participant_addrs = match meta {
        Some(m) if !m.participants.is_empty() => m.participants.clone(),
        _ => {
            if is_gid_keyed(chat) {
                Vec::new() // gid-keyed but no stored members — caller falls back
            } else {
                // legacy "iMessage;+;a,b,c" — members are in the guid itself
                group_ident(chat)
                    .split(',')
                    .filter(|s| !s.is_empty())
                    .map(|s| s.to_string())
                    .collect()
            }
        }
    };
    SendIdentity {
        participant_addrs,
        cv_name: meta.and_then(|m| m.cv_name.clone()),
        gid: if is_gid_keyed(chat) { Some(group_ident(chat)) } else { None },
    }
}

/// The guid to actually SEND on for `chat`. A legacy member-keyed group guid
/// ("iMessage;+;a,b,c") — e.g. a reply typed in an old room that hasn't folded yet —
/// redirects to its gid-keyed guid so the message threads into the real conversation.
/// The redirect fires ONLY when exactly one known group has that member set; if two
/// groups share the same people (the very ambiguity that caused the original bug) we do
/// NOT guess and leave the guid as-is. 1:1 and already-gid guids pass straight through.
pub fn effective_send_guid(chat: &str, groups: &HashMap<String, GroupMeta>) -> String {
    if !chat.contains(";+;") || is_gid_keyed(chat) {
        return chat.to_string();
    }
    let key = members_csv(
        &group_ident(chat)
            .split(',')
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .collect::<Vec<_>>(),
    );
    let mut hits = groups
        .iter()
        .filter(|(guid, m)| is_gid_keyed(guid) && members_csv(&m.participants) == key)
        .map(|(guid, _)| guid);
    match (hits.next(), hits.next()) {
        (Some(guid), None) => guid.clone(), // exactly one match → safe to redirect
        _ => chat.to_string(),              // none, or ambiguous → don't guess
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // The five members from a real multi-person group log.
    fn sibs() -> Vec<String> {
        vec![
            "+15555550601".into(),
            "+15555550602".into(),
            "+15555550603".into(),
            "+15555550604".into(),
            "+15555550605".into(),
        ]
    }

    #[test]
    fn canon_normalizes_handles() {
        assert_eq!(canon("tel:+15555550601"), "+15555550601");
        assert_eq!(canon("5555550601"), "+15555550601"); // 10-digit US → +1
        assert_eq!(canon("+1 (555) 555-0601"), "+15555550601"); // punctuation stripped
        assert_eq!(canon("15555550601"), "+15555550601"); // 11-digit leading 1
        assert_eq!(canon("mailto:Pat@ICLOUD.com"), "pat@icloud.com"); // email lowercased
    }

    // ---- relayed-SMS country-code repair -----------------------------------------
    // Values from the 2026-08-30 bundle: account +15555550611, other party
    // +15555550612, every inbound SMS arriving as "5555550612".

    #[test]
    fn canon_cannot_undo_a_manufactured_plus() {
        assert_eq!(canon("5555550612"), "+15555550612");     // bare: canon handles it
        assert_eq!(canon("tel:+5555550612"), "+5555550612"); // damaged: canon cannot
    }

    #[test]
    fn nanp_shape() {
        assert!(is_nanp_e164("+15555550611"));
        assert!(!is_nanp_e164("+5555550611"));  // the damaged form
        assert!(!is_nanp_e164("+4712345678"));  // Norway: 10 digits, genuinely E.164
        assert!(!is_nanp_e164("pat@icloud.com"));
    }

    #[test]
    fn requalify_repairs_the_logged_handles() {
        let me = "+15555550611";
        for (damaged, fixed) in [
            ("+5555550612", "+15555550612"),
            ("+5555550613", "+15555550613"),
            ("+5555550614", "+15555550614"),
            ("+5555550615", "+15555550615"),
            ("+5555550616", "+15555550616"),
            ("+5555550611", "+15555550611"), // the user's own number, damaged in `re`
        ] {
            assert_eq!(requalify_national(damaged, me), fixed, "{damaged}");
        }
    }

    #[test]
    fn requalify_leaves_everything_else_alone() {
        let me = "+15555550611";
        assert_eq!(requalify_national("+15555550612", me), "+15555550612"); // qualified
        assert_eq!(requalify_national("pat@icloud.com", me), "pat@icloud.com");
        assert_eq!(requalify_national("+30295", me), "+30295");             // short code
        assert_eq!(requalify_national("+61607", me), "+61607");
        assert_eq!(requalify_national("+0123456789", me), "+0123456789");   // bad area
        assert_eq!(requalify_national("+4091234567", me), "+4091234567");   // bad exchange
    }

    #[test]
    fn requalify_never_fires_for_a_non_nanp_account() {
        let me = "+4712345678";
        assert_eq!(requalify_national("+4798765432", me), "+4798765432");
        assert_eq!(requalify_national("+5555550612", me), "+5555550612");
    }

    #[test]
    fn known_limitation_is_documented_by_this_test() {
        // A US account receiving from a real ten-digit Norwegian number is rewritten.
        // This is the accepted cost of repairing at this layer; see the module comment.
        assert_eq!(requalify_national("+4712345678", "+15555550611"), "+14712345678");
    }

    #[test]
    fn repaired_inbound_keys_to_the_same_room_as_outbound() {
        let me = "+15555550611";
        let inbound = requalify_national(&canon("tel:+5555550612"), me);
        assert_eq!(inbound, canon("tel:+15555550612"));
        assert_eq!(format!("iMessage;-;{inbound}"), "iMessage;-;+15555550612");
    }

    #[test]
    fn group_guid_is_gid_keyed_and_lowercased() {
        let g = group_guid_for("C71A3485-5E0D-4974-8B3D-C55BF2EDEA8A");
        assert_eq!(g, "iMessage;+;c71a3485-5e0d-4974-8b3d-c55bf2edea8a");
        assert_eq!(group_ident(&g), "c71a3485-5e0d-4974-8b3d-c55bf2edea8a");
        assert!(is_gid_keyed(&g));
    }

    #[test]
    fn legacy_member_set_guid_is_not_gid_keyed() {
        let legacy = format!("iMessage;+;{}", members_csv(&sibs()));
        assert!(!is_gid_keyed(&legacy)); // contains commas → members, not a gid
        assert!(is_gid_keyed("iMessage;+;chat123")); // no comma → treated as a gid
    }

    #[test]
    fn members_csv_canon_sorts_and_dedups() {
        // Same people, different formats/order/dupes → one stable key.
        let a = members_csv(&sibs());
        let b = members_csv(&vec![
            "tel:+15555550604".into(),
            "(555) 555-0603".into(),
            "5555550601".into(),
            "+15555550602".into(),
            "+15555550605".into(),
            "5555550601".into(), // dupe
        ]);
        assert_eq!(a, b);
        assert_eq!(a, "+15555550601,+15555550602,+15555550603,+15555550604,+15555550605");
    }

    #[test]
    fn resolve_prefers_gid() {
        let guid = resolve_group_guid(Some("C71A3485"), &sibs(), &HashMap::new());
        assert_eq!(guid, "iMessage;+;c71a3485");
    }

    #[test]
    fn resolve_folds_gidless_message_onto_known_gid_thread() {
        // A gid-less group MMS for the same people maps onto the known gid thread
        // instead of forking a members-keyed guid.
        let mut idx = HashMap::new();
        idx.insert(members_csv(&sibs()), "iMessage;+;c71a3485".to_string());
        let guid = resolve_group_guid(None, &sibs(), &idx);
        assert_eq!(guid, "iMessage;+;c71a3485");
    }

    #[test]
    fn resolve_falls_back_to_members_when_unknown() {
        let guid = resolve_group_guid(None, &sibs(), &HashMap::new());
        assert_eq!(guid, format!("iMessage;+;{}", members_csv(&sibs())));
    }

    #[test]
    fn updated_meta_learns_then_preserves_name() {
        // First a named message establishes "the crew".
        let m1 = updated_meta(None, &sibs(), &Some("the crew".into()));
        assert_eq!(m1.cv_name.as_deref(), Some("the crew"));
        assert_eq!(m1.participants.len(), 5);
        // A LATER nameless message must NOT wipe the known name (the routing anchor).
        let m2 = updated_meta(Some(&m1), &sibs(), &None);
        assert_eq!(m2.cv_name.as_deref(), Some("the crew"));
        // A participant-less control message keeps the known members.
        let m3 = updated_meta(Some(&m2), &[], &None);
        assert_eq!(m3.participants.len(), 5);
        // A genuine rename is adopted.
        let m4 = updated_meta(Some(&m3), &sibs(), &Some("the crew 2".into()));
        assert_eq!(m4.cv_name.as_deref(), Some("the crew 2"));
    }

    #[test]
    fn rename_replaces_and_clears_the_name() {
        let named = updated_meta(None, &sibs(), &Some("the crew".into()));
        let renamed = renamed_meta(Some(&named), &sibs(), "  new crew ", 1_000).unwrap();
        assert_eq!(renamed.cv_name.as_deref(), Some("new crew"));
        assert_eq!(renamed.name_changed_ms, Some(1_000));
        assert_eq!(renamed.participants.len(), 5);
        // "Remove Name" arrives as an empty new name and must actually clear it,
        // which updated_meta alone refuses to do.
        let cleared = renamed_meta(Some(&renamed), &[], "", 2_000).unwrap();
        assert_eq!(cleared.cv_name, None);
        assert_eq!(cleared.participants.len(), 5);
    }

    #[test]
    fn a_replayed_older_rename_is_ignored() {
        let newer = renamed_meta(None, &sibs(), "newest", 5_000).unwrap();
        assert!(renamed_meta(Some(&newer), &sibs(), "older", 4_000).is_none());
        // A later message's ordinary meta refresh keeps the high-water mark.
        let refreshed = updated_meta(Some(&newer), &sibs(), &Some("newest".into()));
        assert_eq!(refreshed.name_changed_ms, Some(5_000));
    }

    #[test]
    fn an_unobserved_group_still_sends_imessage() {
        // The default has to stay blue: a group the user just created from the composer
        // has no inbound history, and must not be downgraded to a text.
        assert!(!group_sends_sms(None));
        assert!(!group_sends_sms(Some(&GroupMeta::default())));
    }

    #[test]
    fn a_group_observed_as_sms_replies_as_sms() {
        // The bug: this group's members are not on iMessage, so a blue reply reaches
        // nobody. Only an explicit Some(true) flips it.
        let mms = GroupMeta { is_sms: Some(true), ..Default::default() };
        assert!(group_sends_sms(Some(&mms)));
        let blue = GroupMeta { is_sms: Some(false), ..Default::default() };
        assert!(!group_sends_sms(Some(&blue)));
    }

    #[test]
    fn learning_a_name_or_members_never_forgets_the_service() {
        // updated_meta runs on every inbound message. If it dropped is_sms, the group
        // would revert to blue the moment anyone renamed it or a member list arrived.
        let learned = GroupMeta { is_sms: Some(true), ..Default::default() };
        let after = updated_meta(Some(&learned), &sibs(), &Some("the crew".into()));
        assert_eq!(after.is_sms, Some(true));
        assert_eq!(after.cv_name.as_deref(), Some("the crew"));
        // …and a group that has never been observed stays unknown, not false.
        let fresh = updated_meta(None, &sibs(), &None);
        assert_eq!(fresh.is_sms, None);
    }

    #[test]
    fn send_identity_replays_real_gid_and_name() {
        // THE FIX: sending to the gid-keyed "the crew" replays the real gid + name +
        // members — NOT cv_name:None + a fresh random gid (the bug that forked the thread).
        let guid = "iMessage;+;c71a3485-5e0d-4974-8b3d-c55bf2edea8a";
        let meta = GroupMeta { participants: sibs(), cv_name: Some("the crew".into()), ..Default::default() };
        let id = send_identity(guid, Some(&meta));
        assert_eq!(id.gid.as_deref(), Some("c71a3485-5e0d-4974-8b3d-c55bf2edea8a"));
        assert_eq!(id.cv_name.as_deref(), Some("the crew"));
        assert_eq!(id.participant_addrs, sibs());
    }

    #[test]
    fn send_identity_legacy_guid_has_no_real_gid() {
        // A legacy members-keyed guid can't supply a real gid → caller mints a random
        // one, and members come from the guid itself.
        let legacy = format!("iMessage;+;{}", members_csv(&sibs()));
        let id = send_identity(&legacy, None);
        assert_eq!(id.gid, None);
        assert_eq!(id.participant_addrs, sibs());
    }

    #[test]
    fn two_same_member_groups_stay_distinct() {
        // The whole point of gid-keying: a named group and an unnamed group with the
        // SAME people are different conversations, so a reply can't cross over.
        let named = resolve_group_guid(Some("gid-aaaa"), &sibs(), &HashMap::new());
        let other = resolve_group_guid(Some("gid-bbbb"), &sibs(), &HashMap::new());
        assert_ne!(named, other);
    }

    #[test]
    fn effective_send_guid_redirects_legacy_to_gid_when_unambiguous() {
        // A reply typed in an old member-keyed room redirects to the one known gid.
        let mut groups: HashMap<String, GroupMeta> = HashMap::new();
        let gid = "iMessage;+;c71a3485-5e0d-4974-8b3d-c55bf2edea8a";
        groups.insert(gid.to_string(), GroupMeta { participants: sibs(), cv_name: Some("the crew".into()), ..Default::default() });
        let legacy = format!("iMessage;+;{}", members_csv(&sibs()));
        assert_eq!(effective_send_guid(&legacy, &groups), gid);
    }

    #[test]
    fn effective_send_guid_passthrough_when_unknown() {
        // No gid learned for these people yet → leave the legacy guid alone.
        let groups: HashMap<String, GroupMeta> = HashMap::new();
        let legacy = format!("iMessage;+;{}", members_csv(&sibs()));
        assert_eq!(effective_send_guid(&legacy, &groups), legacy);
    }

    #[test]
    fn effective_send_guid_no_guess_when_ambiguous() {
        // Two groups with the SAME members → never guess; keep the legacy guid.
        let mut groups: HashMap<String, GroupMeta> = HashMap::new();
        groups.insert("iMessage;+;gid-aaaa".into(), GroupMeta { participants: sibs(), cv_name: Some("the crew".into()), ..Default::default() });
        groups.insert("iMessage;+;gid-bbbb".into(), GroupMeta { participants: sibs(), cv_name: None, ..Default::default() });
        let legacy = format!("iMessage;+;{}", members_csv(&sibs()));
        assert_eq!(effective_send_guid(&legacy, &groups), legacy);
    }

    #[test]
    fn effective_send_guid_passes_through_gid_and_dm() {
        let mut groups: HashMap<String, GroupMeta> = HashMap::new();
        groups.insert("iMessage;+;c71a3485".into(), GroupMeta { participants: sibs(), cv_name: None, ..Default::default() });
        assert_eq!(effective_send_guid("iMessage;+;c71a3485", &groups), "iMessage;+;c71a3485"); // already gid
        assert_eq!(effective_send_guid("iMessage;-;+15555550601", &groups), "iMessage;-;+15555550601"); // 1:1
    }

    #[test]
    fn end_to_end_receive_then_reply_threads_into_same_group() {
        // Mirrors the log: receive a the crew message (gid + name), then reply.
        let gid = "C71A3485-5E0D-4974-8B3D-C55BF2EDEA8A";
        let mut by_members: HashMap<String, String> = HashMap::new();

        // INBOUND
        let guid = resolve_group_guid(Some(gid), &sibs(), &by_members);
        let meta = updated_meta(None, &sibs(), &Some("the crew".into()));
        by_members.insert(members_csv(&meta.participants), guid.clone());

        // OUTBOUND (reply)
        let id = send_identity(&guid, Some(&meta));
        // The reply carries the SAME gid it was received on, and the group's name —
        // so Apple threads it into "the crew", not a new members-only chat.
        assert_eq!(id.gid.as_deref(), Some(&group_ident(&guid)[..]));
        assert_eq!(group_guid_for(&id.gid.unwrap()), guid);
        assert_eq!(id.cv_name.as_deref(), Some("the crew"));
    }
}
