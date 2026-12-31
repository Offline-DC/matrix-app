//! Using another Apple device's phone line ("calls on other devices" over Wi-Fi).
//!
//! The SIM phone (an iPhone on the same Apple ID) publishes its line to iCloud KVS as a
//! "bundle" and tells the account's other devices about it over IDS
//! (`com.apple.private.alloy.thumper.keys`). rustpush's [`VoWiFiManager`] does the
//! protocol: it raises `NewBundleKey` when an offer arrives, `CurrentBundles` when the
//! published set changes, and `ActivationReady` once the SIM phone has assigned this
//! device a slot. `activate_carrier` then provisions the line with the carrier and hands
//! back a [`VoWiFiConfig`] — the SIP credentials the line itself (ims_call.rs) registers
//! with.
//!
//! ## What this file owns
//!
//! * The iCloud side the manager needs: a MobileMe [`TokenProvider`], a
//!   [`CloudKitClient`], a [`KeychainClient`] and the [`KeyValueManager`]. The keychain
//!   client is built but never joined to the iCloud Keychain circle — KVS's plain
//!   container doesn't need it, the type just has to exist (owner, 11 Dec 2026).
//! * The GSA session that keeps those working across restarts, persisted through
//!   icloud-auth's `PersistAccountData`. Sign-in no longer leaves only an in-memory
//!   account: the continuation key in that record is what relogs later, so no password
//!   (or password hash) is ever stored.
//! * The manager's events, queued into the same inbound pipeline `nativePollEvents`
//!   drains (types `vowifi_*`). The line's OWN events (ringing, open, ended) do NOT come
//!   this way — see ims_call.rs for why a replayed ring must never be possible.
//! * The four bundle calls Kotlin's VoWiFi state machine drives.
//!
//! ## Persistence
//!
//! Everything credential-shaped is sealed with a keystore AES key before it touches
//! disk, the same way config.plist seals the IDS identity: the GSA record (it carries
//! the continuation key), the MobileMe delegate, the keychain state, the KVS cache (it
//! holds every app's key-value data on the account, not only the phone line) and the
//! VoWiFi state (bundle and peer secrets). cloudkit.plist holds only the DSID and stays
//! plain. nativeLogout deletes all of them, and every writer checks [`SIGNOUT_GEN`] so a
//! callback that fires after a sign-out can't put a file back.

use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use base64::Engine;
use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use keystore::{AesKeystoreKey, EncryptMode, KeystoreAccessRules, KeystoreEncryptKey};
use omnisette::{default_provider, DefaultAnisetteProvider};
use rustpush::cloudkit::{CloudKitClient, CloudKitState};
use rustpush::icloud::kvs::{KeyValueManager, KeyValueState};
use rustpush::ims::VoWiFiConfig;
use rustpush::keychain::{KeychainClient, KeychainClientState};
use rustpush::vowifi::{VoWiFiEvent, VoWiFiManager, VoWiFiState};
use rustpush::{
    login_apple_delegates, APSConnection, APSMessage, AppleAccount, DebugMutex, DebugRwLock,
    IMClient, LoginDelegate, OSConfig, PersistAccountData, PushError, TokenProvider,
    TokenProviderState,
};
use serde::de::DeserializeOwned;
use serde::Serialize;
use tokio::sync::broadcast::error::RecvError;

use crate::{block_on_timeout, err_json, jstr, out, rt, st, RECV_GEN, SIGNOUT_GEN};

type Manager = VoWiFiManager<DefaultAnisetteProvider>;
type Kvs = KeyValueManager<DefaultAnisetteProvider>;

/// The live manager, or None before the client is built / after a disconnect or sign-out.
///
/// A static of its own rather than a field on `AppState`: the manager is built in the
/// background after the client (KVS needs network round-trips before it is usable), and
/// every JNI call here only ever wants the `Arc`, so `st()` — which messaging contends
/// for on every send and poll — never has to be taken for it.
static MANAGER: Mutex<Option<Arc<Manager>>> = Mutex::new(None);

/// Bundles with an activation running in this process right now.
///
/// The activation waits for the SIM phone's `ActivationReady` itself (it subscribes
/// before it starts the PIN exchange). The same broadcast also reaches the forwarder,
/// and without this the forwarder would hand Kotlin that very event a poll later —
/// by which point Kotlin has saved the line as active and would read it as "the other
/// phone changed the line" and provision the carrier a second time.
static ACTIVATING: Mutex<Option<HashSet<String>>> = Mutex::new(None);

/// Files this module persists in the app's files dir. nativeLogout deletes them all.
pub(crate) const VOWIFI_FILES: &[&str] = &[
    "gsa.plist",
    "token_provider.plist",
    "cloudkit.plist",
    "keychain.plist",
    "kvs.plist",
    "vowifi.plist",
];

fn path(dir: &str, name: &str) -> PathBuf {
    Path::new(dir).join(name)
}

// ---- sealing ----------------------------------------------------------------------

/// Keystore alias of the AES key that seals this module's files. Stable for the same
/// reason `IDENTITY_TAG` is: changing it strands every sealed file on existing installs.
const SEAL_KEY: &str = "smarttxt:icloud-storage-key";

fn seal_key() -> Result<AesKeystoreKey, String> {
    AesKeystoreKey::ensure(
        SEAL_KEY,
        256,
        KeystoreAccessRules {
            block_modes: vec![EncryptMode::Gcm],
            can_encrypt: true,
            can_decrypt: true,
            ..Default::default()
        },
    )
    .map_err(|e| format!("seal key: {e}"))
}

fn seal(bytes: &[u8]) -> Result<Vec<u8>, String> {
    seal_key()?.encrypt(bytes, &mut EncryptMode::Gcm).map_err(|e| format!("seal: {e}"))
}

fn unseal(bytes: &[u8]) -> Result<Vec<u8>, String> {
    seal_key()?.decrypt(bytes, &EncryptMode::Gcm).map_err(|e| format!("unseal: {e}"))
}

fn to_binary_plist<T: Serialize>(value: &T) -> Result<Vec<u8>, String> {
    let mut buf = Vec::new();
    plist::to_writer_binary(&mut buf, value).map_err(|e| format!("plist: {e}"))?;
    Ok(buf)
}

/// Write `bytes` to `target` through a sibling temp file, so a process killed mid-write
/// (a 916 MB phone does that) leaves the previous file rather than half of a new one.
fn write_atomically(target: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let tmp = target.with_extension("tmp");
    std::fs::write(&tmp, bytes)?;
    std::fs::rename(&tmp, target)
}

fn save_sealed<T: Serialize>(target: &Path, value: &T) {
    match to_binary_plist(value).and_then(|b| seal(&b)) {
        Ok(sealed) => {
            if let Err(e) = write_atomically(target, &sealed) {
                log::warn!("VoWiFi: couldn't write {}: {e}", target.display());
            }
        }
        // Never fall back to writing it in the clear.
        Err(e) => log::error!("VoWiFi: not writing {} ({e})", target.display()),
    }
}

fn load_sealed<T: DeserializeOwned>(target: &Path) -> Option<T> {
    let sealed = std::fs::read(target).ok()?;
    match unseal(&sealed).and_then(|b| plist::from_bytes(&b).map_err(|e| format!("plist: {e}"))) {
        Ok(v) => Some(v),
        Err(e) => {
            log::warn!("VoWiFi: {} unreadable ({e})", target.display());
            None
        }
    }
}

/// A writer for a persisted state that stops writing once the user signs out, so a
/// rustpush callback landing after nativeLogout can't recreate a file it just deleted.
fn sealed_writer<T: Serialize + 'static>(target: PathBuf) -> Box<dyn Fn(&T) + Send + Sync> {
    let signout_gen = SIGNOUT_GEN.load(Ordering::SeqCst);
    Box::new(move |value: &T| {
        if SIGNOUT_GEN.load(Ordering::SeqCst) != signout_gen {
            return;
        }
        save_sealed(&target, value);
    })
}

/// The GSA session writer handed to `AppleAccount::new_with_anisette`.
///
/// icloud-auth calls it whenever the session changes: after SRP (tokens, the
/// continuation key, DSID/ADSID), after 2FA or a security key, after postdata. A
/// password hash is never in it — `login_email_pass_inner` clears `hashed_password`
/// once Apple has issued a continuation key, and every later relog uses that key.
pub(crate) fn gsa_writer(dir: &str) -> Box<dyn FnMut(&PersistAccountData) + Send + Sync> {
    let write = sealed_writer::<PersistAccountData>(path(dir, "gsa.plist"));
    Box::new(move |p| write(p))
}

pub(crate) fn load_gsa(dir: &str) -> Option<PersistAccountData> {
    load_sealed(&path(dir, "gsa.plist"))
}

// ---- after sign-in ---------------------------------------------------------------------

/// Fetch the MobileMe delegate for a fresh registration and write the state the iCloud
/// clients are rebuilt from on every start.
///
/// Best effort, and deliberately a SEPARATE delegate request from the IDS one that
/// registration makes. `login_apple_delegates` fails as a whole if any delegate it was
/// asked for fails, so asking for `[IDS, MobileMe]` in one go would let an iCloud-side
/// refusal block iMessage sign-in. Here a failure only means VoWiFi isn't offered.
pub(crate) async fn prepare_icloud_after_login(
    account: &AppleAccount<DefaultAnisetteProvider>,
    os_config: &dyn OSConfig,
    dir: &str,
) {
    let Some(persisted) = account.persisted.as_ref() else {
        log::warn!("VoWiFi: no persisted GSA session after sign-in — iCloud services unavailable");
        return;
    };
    let dsid = persisted.dsid.to_string();
    let adsid = persisted.adsid.clone();
    let mme = match login_apple_delegates(account, None, os_config, &[LoginDelegate::MobileMe]).await {
        Ok(d) => match d.mobileme {
            Some(m) => m,
            None => {
                log::warn!("VoWiFi: Apple returned no MobileMe delegate — calls on other devices unavailable");
                return;
            }
        },
        Err(e) => {
            log::warn!("VoWiFi: MobileMe delegate refused ({e}) — calls on other devices unavailable");
            return;
        }
    };
    match KeychainClientState::new(dsid.clone(), adsid, &mme) {
        Some(k) => save_sealed(&path(dir, "keychain.plist"), &k),
        None => {
            log::warn!("VoWiFi: MobileMe delegate has no keychain config — iCloud services unavailable");
            return;
        }
    }
    match CloudKitState::new(dsid) {
        Some(c) => {
            if let Err(e) = to_binary_plist(&c).and_then(|b| {
                write_atomically(&path(dir, "cloudkit.plist"), &b).map_err(|e| e.to_string())
            }) {
                log::warn!("VoWiFi: couldn't write cloudkit.plist: {e}");
                return;
            }
        }
        None => return,
    }
    save_sealed(
        &path(dir, "token_provider.plist"),
        &TokenProviderState { mme: Some(mme), refreshed: SystemTime::now() },
    );
    log::info!("VoWiFi: iCloud state written for this sign-in (MobileMe delegate, CloudKit, keychain)");
}

// ---- building the services -------------------------------------------------------------

/// Rebuild the iCloud clients from what [`prepare_icloud_after_login`] and the GSA
/// writer left on disk. None when this sign-in predates them (the user signs in again
/// to get them) or anything is unreadable.
async fn build_kvs(dir: &str, os_config: &Arc<dyn OSConfig>, connection: &APSConnection) -> Option<Arc<Kvs>> {
    let persisted = load_gsa(dir)?;
    let token_state: TokenProviderState = load_sealed(&path(dir, "token_provider.plist")).unwrap_or_default();
    let keychain_state: KeychainClientState = load_sealed(&path(dir, "keychain.plist"))?;
    let cloudkit_state: CloudKitState = plist::from_file(path(dir, "cloudkit.plist")).ok()?;
    let kvs_state: KeyValueState = load_sealed(&path(dir, "kvs.plist")).unwrap_or_default();

    let gsa = os_config.get_gsa_config(&*connection.state.read().await, false);
    let anisette = default_provider(gsa.clone(), Path::new(dir).join("anisette"));
    let account = match AppleAccount::new_with_anisette(gsa, anisette.clone(), Some(persisted), gsa_writer(dir)) {
        Ok(a) => a,
        Err(e) => {
            log::warn!("VoWiFi: couldn't restore the GSA session ({e})");
            return None;
        }
    };
    let token_provider = TokenProvider::new(
        Arc::new(DebugMutex::new(account)),
        os_config.clone(),
        token_state,
        sealed_writer(path(dir, "token_provider.plist")),
    );
    let cloudkit = Arc::new(CloudKitClient {
        anisette: anisette.clone(),
        state: DebugRwLock::new(cloudkit_state),
        config: os_config.clone(),
        token_provider: token_provider.clone(),
    });
    let keychain = Arc::new(KeychainClient {
        anisette,
        token_provider,
        state: DebugRwLock::new(keychain_state),
        config: os_config.clone(),
        update_state: sealed_writer(path(dir, "keychain.plist")),
        container: tokio::sync::Mutex::new(None),
        security_container: tokio::sync::Mutex::new(None),
        client: cloudkit.clone(),
    });
    Some(Arc::new(KeyValueManager {
        keychain,
        client: cloudkit,
        container: tokio::sync::Mutex::new(None),
        encrypted_container: tokio::sync::Mutex::new(None),
        state: DebugRwLock::new(kvs_state),
        update_state: sealed_writer(path(dir, "kvs.plist")),
    }))
}

/// Build the manager for the client that was just built, in the background.
///
/// Called by `build_client_and_receive` once the receive loop exists. Spawned rather
/// than awaited: `VoWiFiManager::new` opens the KVS watch (CloudKit round trips), which
/// must never hold up messaging — and anything in it that panics stays in this task.
/// `my_gen` is the receive loop's generation; a newer loop (a reconnect) or a sign-out
/// makes this build stand down instead of publishing a manager for a dead connection.
pub(crate) fn start(dir: String, os_config: Arc<dyn OSConfig>, connection: APSConnection, client: Arc<IMClient>, my_gen: u64) {
    rt().spawn(async move {
        let Some(kvs) = build_kvs(&dir, &os_config, &connection).await else {
            log::info!("VoWiFi: no iCloud session on this sign-in — calls on other devices not offered");
            return;
        };
        let state: VoWiFiState = load_sealed(&path(&dir, "vowifi.plist")).unwrap_or_default();
        let held = held_keys(&dir);
        // Bounded: opening the KVS watch is CloudKit round trips with no timeout of
        // their own, and a request that never answers would otherwise leave the
        // line's offers and changes unheard for the life of this connection.
        let built = tokio::time::timeout(
            Duration::from_secs(120),
            VoWiFiManager::new(connection, client.identity.clone(), kvs, state, sealed_writer(path(&dir, "vowifi.plist"))),
        )
        .await;
        let Ok(manager) = built else {
            log::warn!("VoWiFi: the manager didn't come up within 2 minutes — not offered on this connection");
            return;
        };
        let manager = Arc::new(manager);
        let updates = manager.updates.subscribe();
        {
            let mut slot = MANAGER.lock().unwrap_or_else(|p| p.into_inner());
            if RECV_GEN.load(Ordering::SeqCst) != my_gen {
                log::info!("VoWiFi: manager built for a superseded connection — dropped");
                return;
            }
            *slot = Some(manager);
        }
        log::info!("VoWiFi: manager up");
        st().queue_event(serde_json::json!({ "type": "vowifi_ready", "bundle_ids": held }));
        forward(updates).await;
    });
}

/// Drop the manager: its APS interest token and KVS watch belong to a connection that is
/// going away (a disconnect) or a login that is (a sign-out).
pub(crate) fn stop() {
    let old = MANAGER.lock().unwrap_or_else(|p| p.into_inner()).take();
    if old.is_some() {
        log::info!("VoWiFi: manager stopped");
    }
}

fn manager() -> Option<Arc<Manager>> {
    MANAGER.lock().unwrap_or_else(|p| p.into_inner()).clone()
}

/// Hand one APS message to the manager (KVS change pushes, the SIM phone's key and PIN
/// messages). Spawned: a KVS sync it starts must not hold up the receive loop's strict
/// message order.
pub(crate) fn dispatch(msg: &APSMessage) {
    let Some(m) = manager() else { return };
    let msg = msg.clone();
    rt().spawn(async move {
        if let Err(e) = m.handle(msg).await {
            log::warn!("VoWiFi: push handling failed: {e}");
        }
    });
}

/// Queue the manager's events for Kotlin. Ends when the manager is dropped.
async fn forward(mut updates: tokio::sync::broadcast::Receiver<VoWiFiEvent>) {
    loop {
        let event = match updates.recv().await {
            Ok(e) => e,
            Err(RecvError::Lagged(n)) => {
                log::warn!("VoWiFi: forwarder lagged, {n} event(s) lost");
                continue;
            }
            Err(RecvError::Closed) => break,
        };
        let json = match event {
            VoWiFiEvent::NewBundleKey { bundle } => {
                log::info!("VoWiFi: NewBundleKey for …{}", short(&bundle));
                serde_json::json!({ "type": "vowifi_new_bundle_key", "bundle": bundle })
            }
            VoWiFiEvent::CurrentBundles { bundle_ids } => {
                log::info!(
                    "VoWiFi: CurrentBundles [{}]",
                    bundle_ids.iter().map(|b| format!("…{}", short(b))).collect::<Vec<_>>().join(", ")
                );
                serde_json::json!({ "type": "vowifi_current_bundles", "bundle_ids": bundle_ids })
            }
            VoWiFiEvent::ActivationReady { bundle_id, phone_number } => {
                if is_activating(&bundle_id) {
                    log::info!("VoWiFi: ActivationReady consumed by the activation in progress");
                    continue;
                }
                log::info!("VoWiFi: ActivationReady");
                serde_json::json!({ "type": "vowifi_activation_ready", "bundle_id": bundle_id, "phone_number": phone_number })
            }
        };
        st().queue_event(json);
    }
    log::info!("VoWiFi: forwarder ended");
}

fn is_activating(bundle: &str) -> bool {
    ACTIVATING
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .as_ref()
        .is_some_and(|s| s.contains(bundle))
}

/// Marks a bundle as activating for as long as it lives — including through a panic or
/// a timeout that drops the activation future, either of which would strand a plain
/// insert/remove pair and silence that bundle's `ActivationReady` for good.
struct ActivatingGuard(String);

impl ActivatingGuard {
    fn new(bundle: &str) -> Self {
        ACTIVATING
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .get_or_insert_with(HashSet::new)
            .insert(bundle.to_string());
        Self(bundle.to_string())
    }
}

impl Drop for ActivatingGuard {
    fn drop(&mut self) {
        if let Some(s) = ACTIVATING.lock().unwrap_or_else(|p| p.into_inner()).as_mut() {
            s.remove(&self.0);
        }
    }
}

// ---- the line's config ---------------------------------------------------------------

/// The config Kotlin stores and hands back to `nativeVowifiConnectSip`: the plist,
/// sealed, base64. Opaque to Kotlin on purpose — it carries the SIP password and, for an
/// ePDG carrier, the tunnel's private key, none of which belongs in SharedPreferences.
fn seal_config(config: &VoWiFiConfig) -> Result<String, String> {
    let sealed = seal(&to_binary_plist(config)?)?;
    Ok(base64::engine::general_purpose::STANDARD.encode(sealed))
}

pub(crate) fn unseal_config(sealed: &str) -> Result<VoWiFiConfig, String> {
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(sealed.trim())
        .map_err(|e| format!("config: {e}"))?;
    plist::from_bytes(&unseal(&bytes)?).map_err(|e| format!("config: {e}"))
}

/// The last six characters of a bundle id: enough to tell bundles apart in a log.
fn short(bundle: &str) -> &str {
    bundle.char_indices().rev().nth(5).map_or(bundle, |(i, _)| &bundle[i..])
}

/// Bundle ids, shortened, for a log line.
fn shorts(ids: &[String]) -> String {
    ids.iter().map(|b| format!("…{}", short(b))).collect::<Vec<_>>().join(", ")
}

/// The bundles the iPhone publishes (`phone.services.<id>`), from the local KVS copy.
async fn published(m: &Manager) -> Vec<String> {
    m.kvs
        .entries("com.apple.coretelephony")
        .await
        .into_iter()
        .filter_map(|k| k.strip_prefix("phone.services.").map(str::to_string))
        .collect()
}

/// Which bundles this phone holds the iPhone's key for, read from the saved state since
/// rustpush keeps that list private. Sent to Kotlin with `vowifi_ready`, which offers
/// them all (VoWiFiManagerState.onHeldKeys): one key message from the iPhone can carry
/// keys for several bundles, raised as NewBundleKeys in no set order.
fn held_keys(dir: &str) -> Vec<String> {
    let held: Vec<String> = load_sealed::<plist::Value>(&path(dir, "vowifi.plist"))
        .and_then(|v| v.into_dictionary())
        .and_then(|mut d| d.remove("bundle_secrets"))
        .and_then(|v| v.into_dictionary())
        .map(|d| d.keys().cloned().collect())
        .unwrap_or_default();
    log::info!("VoWiFi: holding the iPhone's key for [{}]", shorts(&held));
    held
}

/// A rustpush error as text for the JSON Kotlin gets back. Display, not Debug, so the
/// message is the human one.
fn describe(e: &PushError) -> String {
    format!("{e}")
}

// ---- JNI ------------------------------------------------------------------------------

/// The number a bundle carries, for the settings switch: `{"number":"+1…"}` or
/// `{"error":"…"}`. Reads the local KVS copy, syncing once if the bundle isn't there yet
/// (the offer can arrive over IDS before the KVS push that carries the bundle itself).
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiBundleNumber<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    bundle: JString<'l>,
) -> jstring {
    let bundle = jstr(&mut env, &bundle);
    let Some(m) = manager() else {
        log::info!("VoWiFi: number for …{} not read: the manager isn't up yet", short(&bundle));
        return out(&mut env, err_json("calls on other devices aren't ready yet"));
    };
    let r = block_on_timeout(30, "reading the other phone's number timed out", async move {
        let r = match m.get_bundle_number(&bundle).await {
            Ok(n) => Ok(n),
            // Not in the local KVS copy yet: sync once and try again.
            Err(_) => match m.kvs.sync().await {
                Ok(()) => m.get_bundle_number(&bundle).await.map_err(|e| describe(&e)),
                Err(e) => Err(format!("KVS sync failed: {}", describe(&e))),
            },
        };
        // This read decides whether the switch shows, so every outcome is logged —
        // never the number itself.
        match &r {
            Ok(_) => log::info!("VoWiFi: number for …{} readable", short(&bundle)),
            Err(e) => log::warn!(
                "VoWiFi: number for …{} not readable ({e}); KVS publishes [{}]",
                short(&bundle),
                shorts(&published(&m).await)
            ),
        }
        r
    });
    out(&mut env, match r {
        Ok(number) => serde_json::json!({ "number": number }).to_string(),
        Err(e) => err_json(e),
    })
}

/// Turn the line on: sync KVS, subscribe, run the PIN exchange with the SIM phone, wait
/// up to 30 s for its `ActivationReady`, then provision with the carrier.
/// `{"config":"<sealed>"}` or `{"error":"…"}`.
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiActivate<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    bundle: JString<'l>,
) -> jstring {
    let bundle = jstr(&mut env, &bundle);
    let Some(m) = manager() else {
        return out(&mut env, err_json("calls on other devices aren't ready yet"));
    };
    let r = block_on_timeout(120, "turning on calls timed out", async move {
        let _activating = ActivatingGuard::new(&bundle);
        if let Err(e) = m.kvs.sync().await {
            // Not fatal: the bundle may already be in the local copy.
            log::warn!("VoWiFi activate: KVS sync failed ({e}) — using the local copy");
        }
        // Subscribed BEFORE the exchange: when nothing is pending the exchange re-checks
        // readiness itself and can raise ActivationReady before it returns.
        let mut updates = m.updates.subscribe();
        m.do_pin_exchange_ext(&bundle).await.map_err(|e| format!("PIN exchange: {}", describe(&e)))?;
        let wanted = bundle.clone();
        let ready = tokio::time::timeout(Duration::from_secs(30), async move {
            loop {
                match updates.recv().await {
                    Ok(VoWiFiEvent::ActivationReady { bundle_id, .. }) if bundle_id == wanted => return true,
                    Ok(_) | Err(RecvError::Lagged(_)) => continue,
                    Err(RecvError::Closed) => return false,
                }
            }
        })
        .await;
        if !matches!(ready, Ok(true)) {
            return Err("Your iPhone didn't answer. Make sure it's on and nearby, then try again.".to_string());
        }
        let config = m.activate_carrier(&bundle).await.map_err(|e| format!("carrier: {}", describe(&e)))?;
        log::info!("VoWiFi: line activated");
        seal_config(&config)
    });
    out(&mut env, match r {
        Ok(config) => serde_json::json!({ "config": config }).to_string(),
        Err(e) => err_json(e),
    })
}

/// Provision again after the SIM phone changed the line (`ActivationReady` for the
/// bundle in use). `{"config":"<sealed>"}` or `{"error":"…"}`.
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiReactivate<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    bundle: JString<'l>,
) -> jstring {
    let bundle = jstr(&mut env, &bundle);
    let Some(m) = manager() else {
        return out(&mut env, err_json("calls on other devices aren't ready yet"));
    };
    let r = block_on_timeout(90, "re-activating the line timed out", async move {
        let config = m.activate_carrier(&bundle).await.map_err(|e| describe(&e))?;
        seal_config(&config)
    });
    out(&mut env, match r {
        Ok(config) => serde_json::json!({ "config": config }).to_string(),
        Err(e) => err_json(e),
    })
}

/// Answer a new key for the bundle in use (the SIM phone turned its switch off and on):
/// sync KVS and run the PIN exchange. The SIM phone's answer arrives later as
/// `vowifi_activation_ready`. `{"ok":true}` or `{"error":"…"}`.
#[no_mangle]
pub extern "system" fn Java_com_offline_dpadmessenger_backend_smarttxt_RustPushNative_nativeVowifiExchangeKey<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    bundle: JString<'l>,
) -> jstring {
    let bundle = jstr(&mut env, &bundle);
    let Some(m) = manager() else {
        return out(&mut env, err_json("calls on other devices aren't ready yet"));
    };
    let r = block_on_timeout(60, "the key exchange timed out", async move {
        if let Err(e) = m.kvs.sync().await {
            log::warn!("VoWiFi key exchange: KVS sync failed ({e}) — using the local copy");
        }
        m.do_pin_exchange_ext(&bundle).await.map_err(|e| describe(&e))
    });
    out(&mut env, match r {
        Ok(()) => serde_json::json!({ "ok": true }).to_string(),
        Err(e) => err_json(e),
    })
}
