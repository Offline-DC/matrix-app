# Signal and WhatsApp without a smartphone (Dumbest plan)

Branch `feature/standalone-messaging` in this repo and in `launcher`.
Phone-side notes are in `launcher/STANDALONE_MESSAGING_PLAN.md`.

## The problem

Both messengers were built into the phone as a **linked device**. WhatsApp's
phone-number page is swapped for "scan this QR from your phone" by the
launcher's accessibility service; the built-in Signal only knows how to show a
link QR. That is right for Dumb and Dumber, where a smartphone is in the
picture. A Dumbest customer has no smartphone, so both apps end at a QR nobody
can scan.

"Done" is: on a Dumbest phone, WhatsApp and Signal can each be set up with the
flip as the account's **main device**, the user is told plainly what that does
before it happens, and (Signal) a computer can still be linked and unlinked
from the flip. Every other plan behaves exactly as before.

## What becoming the main device does

This is why there is a warning page and why it is not a toast.

| | WhatsApp | Signal |
|---|---|---|
| App on the old phone | signed out | stops working |
| Linked computers | signed out; re-link from the flip | unlinked; re-link from the flip |
| Chat history | stays on the old phone | stays on the old phone |
| Contacts notice | nothing | "safety number changed" |
| Keeping linked computers | open WhatsApp on the flip every 14 days | open Signal on the flip every ~30 days |
| Phone reset or lost | register again, empty | register again, empty, another safety-number change |

Sources: WhatsApp Help Center ("About changing phones", "About linked
devices"); Signal Support ("Linked devices", "Signal PIN / registration lock").

## Three ways to do Signal

| | A. Extend our client to register as primary | B. Ship the official Signal app for Dumbest, mouse-driven like WhatsApp | C. A Dumb.Co-hosted "primary" the flip links to |
|---|---|---|---|
| Mechanism | `:signal` learns `POST /v1/registration`, profile write, pre-key upkeep, device linking | install Signal-Android, steer it with the accessibility service | a server-side Signal client per customer holds the primary; the flip links as today |
| Who holds the keys | the flip | the flip | **our servers** |
| Cost per user | none | ~100 MB+ of storage and RAM on Android Go | a running process and storage per customer |
| Moving parts | ours to maintain against Signal's protocol | Signal's UI on a 240×320 D-pad screen; an APK to keep updated | a whole new service; SMS codes relayed to it |
| Failure modes | Signal changes registration; captcha on a D-pad | UI unusable or changes under us; storage full | we can read customers' Signal; one breach is everyone |
| Enables later | Signal PIN, change number, no smartphone ever | nothing of ours | nothing we should want |

**Chosen: A.** C is disqualified by the first row that matters: the site says
Signal traffic never passes through our infrastructure, and C makes us the
holder of every customer's identity key. B gets registration, PIN and linking
for free and is the fallback if the captcha proves undoable on the flip, but it
abandons the D-pad Signal UI that is the reason Signal is usable on this phone
at all, and it costs storage these phones do not have. A is the most code, and
all of it is in one module that already speaks the protocol.

WhatsApp has no such choice: it is WhatsApp's own app, so the change is to
stop redirecting its number page (launcher).

## What was built here (`dpad-messenger-backend/signal`)

- `SignalRegistrationApi` — the HTTP a primary makes: verification session,
  captcha, code, `POST /v1/registration`, `PUT /v1/profile`, pre-key counts and
  top-up, device list / unlink, provisioning code and message.
- `SignalRegistrationClient` — the state machine the screens render. Not
  resumable across process death on purpose (it would mean persisting identity
  keys for an account that may never exist).
- `SignalPrimary` / `PrimaryKeyMaterial` — everything a primary must invent
  (both identity keys, profile key, account entropy pool, media-root key), the
  profile write, and the `ProvisionMessage` + envelope for linking a device.
  `ProvisioningCipher.encrypt` is the mirror of the existing `decrypt`.
- `SignalPreKeyMaintainer` — tops up one-time pre-keys below 10, each time the
  repository is built, **for linked devices too** (nothing ever uploaded a second batch).
- `SignalDeviceLinker` — list, unlink, link by scanned QR.
- UI: `SignalRegisterFlow` (name + number → captcha WebView → code),
  `SignalDevicesScreen`, and primary-aware copy on the reconnect screen.
- `SignalApp` shows registration instead of the link QR when
  `SignalConfig.standalone` says so. The host must have the user's agreement
  before it returns true.
- `SignalAccount.isPrimary` is `deviceId == 1`, not a second flag.

**Wire format.** Paths, verbs, JSON field names and status codes were read out
of Signal-Android v8.39.2 (`lib/network/.../RegistrationApiV2.kt`,
`LinkDeviceApi.kt`, `ProfileApi.kt`, `ProfileCipher.java`, `PreKeysSyncJob.kt`),
not from memory and not from older notes in this repo.

## Decisions worth knowing about

- **`storage` capability is false.** We read Storage Service and never write
  it. Claiming it would have a later-linked Desktop wait for a contact list
  that never appears.
- **No push challenge.** The official apps can skip the captcha by answering a
  silent push through Signal's own Firebase project. We are not in that
  project, so for us it is always the captcha; a session that asks only for a
  push is reported as a dead end rather than shown as a puzzle.
- **Registration lock (423) is a wait, not a PIN prompt.** Entering a Signal
  PIN needs SVR2 (attested enclave); not built. The screen says to turn the
  lock off on the old phone or wait it out.
- **After the account exists, nothing may report failure.** A failed pre-key
  upload or profile write leaves a working account the next launch repairs; a
  "didn't work" screen there would invite a second registration.
- **Linking sends no history.** `ephemeralBackupKey` is left out, which is how
  a new device is told not to wait for one.

## Not built

1. **Signal PIN / SVR2**, and therefore restoring the old profile and contact
   list, and unlocking a registration-locked number.
2. **Storage Service writes** (contact list, account record). A linked Desktop
   gets names from profiles and its own sync requests, which this client does
   not answer either (`SyncMessage.Request` for contacts/keys/blocked).
3. **Signed pre-key and Kyber last-resort rotation.** Needs age-aware pre-key
   storage; costs forward secrecy on first messages, not delivery.
4. **Contacts from the phone's address book** as the primary source of names.
   Not checked whether `SignalContactDiscovery` already covers a phone with no
   primary pushing its address book.
5. **Captcha fallback** on another device via a dumb.co page.
6. **Change number**, and converting an existing linked install to primary
   without logging out first.
7. **"I don't have a smartphone" on Dumb/Dumber.** The gate is the plan.

## Not verified

- Nothing has talked to `chat.signal.org`. The tests pin our requests to the
  shapes in Signal-Android's client; they cannot show the server accepts them
  from this client.
- Nothing has run on a phone: the captcha with a D-pad pointer in a WebView,
  the text fields with T9, the camera scan for linking.
- Linking has been checked by opening our envelope with this module's own
  `ProvisioningCipher.decrypt` (the code that is linked by real primaries
  today). Signal Desktop accepting it is inferred.

## How to try it

1. Put a test line on the Dumbest plan (or set `plan_tier=dumbest` in the
   launcher's `device_pairing` prefs) on a phone with a **spare number that has
   no Signal account you care about**.
2. Open Signal → warning → continue → name, number → puzzle → code.
3. Long-press the Signal tile → link → scan Signal Desktop's QR.
4. Watch `SignalRepo` for `pre-key top-up:` on the next launch.

## The captcha at 240 px: what was measured

Loaded `signalcaptchas.org/registration/generate.html` in headless Chrome with
an Android WebView user agent at 240 × 250 (the space the WebView gets), from
a cloud machine, 14 Dec 2026. Not solved, only measured.

- The "I am human" widget is **302 px wide**; at 100% its checkbox sits half
  off the left edge of a 240 px screen.
- Pressing it opened a challenge **320 × 400 px**.
- The challenge served was a **drag-the-piece puzzle**, not "pick the images".
  hCaptcha chooses the type; a different one may come up on a phone.

So the WebView now opens at 75% (`setInitialScale(75)`): 320 px fits across,
and the puzzle scrolls vertically (400 px at 75% is 300; about 250 are
visible). What cannot be answered from here is whether the launcher cursor's
drag mode is good enough to drag a piece, and whether targets at 75% are
hittable. That is the first thing to try on a phone, and it decides between
this, the dumb.co relay fallback, and option B.

## Independent review (second agent, read-only) and what was done

| Finding | Action |
|---|---|
| Account could be lost after Signal had already switched the number (Back during "setting up", or a Keystore throw) | Account is saved through `onAccountCreated` the moment the 200 arrives; follow-ups run under `NonCancellable` and `runCatching`; Back is swallowed while working. Tested. |
| Linking never completed: the effect cleared its own key and cancelled itself mid-request | QR is cleared after `link()` returns; the call is non-cancellable. Not unit-testable (Compose); needs a phone. |
| WhatsApp number page reachable un-warned inside the shared 15 s cooldown | Warning no longer uses the cooldown (the activity is singleTop). |
| Already-verified session showed a code field for a text that never comes | Goes straight to creating the account. Tested. |
| Cursor switched off under the captcha after screen-off or a call | Pointer is re-asserted every 2 s while the puzzle is up. |
| No Back handling; "call me" too soon discarded a valid session | `BackHandler`s added; a 429 on a re-send keeps the code screen. Tested. |
| Failed profile write was never repaired | Name is kept (`SignalPendingProfile`) and retried when the repository builds. |
| `standalone` read once in a singleTask activity | `SignalApp(standaloneKey)`, fed from `onResume`. |
| Nightly cleanup would delete only-copy media if the tier stopped being reported | Cleanup asks `keepWhatsAppMedia` (standalone, or ever agreed to the WhatsApp warning). Tested. |
| A test that could not fail (signed vs Kyber store) | Assertion now names the store. |

Left as found: Signal's number field is prefilled from the launcher's stored
number, which has been stale before (it is visible and editable);
re-registration does not clear old Signal sessions from the protocol store;
`GET /v1/devices`, `DELETE /v1/devices/{id}` and `GET /v2/keys` could not be
checked against the reference checkout (upstream now reaches them through
libsignal's typed services) and are from the server's long-standing REST shape.
