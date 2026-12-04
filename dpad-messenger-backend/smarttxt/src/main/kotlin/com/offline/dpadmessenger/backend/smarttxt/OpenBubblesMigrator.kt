package com.offline.dpadmessenger.backend.smarttxt

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import com.offline.dpadmessenger.backend.smarttxt.transport.Handles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-time, on-device migration from OpenBubbles into Smart Txt.
 *
 * Both apps are rustpush, so OpenBubbles' persisted registration maps 1:1 onto
 * ours (confirmed on device 2026-07-08): `hw_info.plist` (push + identity +
 * os_config) and `id.plist` (Vec<IDSUser>). We copy those out of OB's private dir
 * **with root** (this fleet is rooted; root comes from the host launcher's root
 * service via [SmartTxtConfig.rootAccess]) and hand them to
 * [RustPushNative.nativeImportOpenBubbles], which rewrites them as OUR `config.plist`
 * (device identity comes from the `dumb`, persisted separately). The KEYSTORE
 * (`keystore_s.plist`) is deliberately NOT migrated — it's encrypted with OB's
 * device key and unusable; a fresh keystore is created and repopulated on
 * re-registration — then stamp the account REGISTERED, so the app resumes that iMessage
 * session with no re-login. Validation runs through the NAC server (no relay).
 *
 * The MESSAGE HISTORY comes across too, in a separate pass ([ObHistoryImporter]):
 * because we reuse OpenBubbles' registration rather than registering a new device,
 * Apple treats this history as already delivered and will not backfill it, so the
 * ObjectBox store is the only copy — and the uninstall below deletes it. That import
 * is strictly advisory: it never fails the migration (see PHASE 2.5).
 *
 * Failure is best-effort: if root is missing, OB isn't logged in, or the import
 * fails, [migrate] returns `ok=false` and the caller falls through to the normal
 * setup screen. The staging dir (which briefly holds private keys) is always wiped
 * in `finally`.
 *
 * What is NOT reversible is the last step: on EVERY outcome — success, manual-sign-in
 * fallback, hard failure, or crash — [migrate] UNINSTALLS OpenBubbles (see
 * [retireOpenBubbles]) rather than merely disabling it.
 *
 * [migrate] is not the only path to that uninstall, though — it only runs when [available]
 * says a transfer is on the table. [sweepOnLaunch] closes that gap: it runs on EVERY Smart
 * Txt launch and retires an OpenBubbles that no transfer is going to consume (already
 * migrated, already signed in, or reinstalled by a rollback off the beta build).
 *
 * Two rustpush apps holding one push identity make Apple thrash both, and a disabled OB is
 * one `pm enable` away from doing exactly that. Because the uninstall wipes `/data/data/$OB_PKG`, it runs from
 * `finally` AFTER every read of OB's files, and a failed migration cannot be retried
 * against OpenBubbles afterwards.
 */
object OpenBubblesMigrator {

    private const val TAG = "ObMigrator"
    const val OB_PKG = "com.openbubbles.messaging"
    private const val OB_DATA = "/data/data/$OB_PKG"
    private const val OB_FILES = "$OB_DATA/files"

    // Two phases. PHASE 1 (identity, HARD): hw_info.plist + dumb → the NAC device
    // identity (os_config.plist + dumb). Without it there's no validation path (no
    // relay), so a failure aborts with the failure screen. PHASE 2 (login, SOFT):
    // id.plist → reuse OpenBubbles' registration; if it's missing/broken we keep the
    // staged identity and route to manual sign-in.
    // (hw_info.plist + dumb are the identity sources; hw_info is staged in migrate(), and
    // the dumb is sourced there too — preferring Smart Txt's own over OpenBubbles'.)
    //
    // The KEYSTORE is now migrated by DECRYPTING it on-device: OpenBubbles' keystore_s.plist is
    // sealed with a hardware AndroidKeyStore AES key (`keystore:software:encryptor`) created
    // no-auth-required. We can't extract that key, but on this rooted device we RUN our bundled
    // `dec.jar` under app_process AS OpenBubbles' uid so its own keystore decrypts the file →
    // a plaintext `keystore.plist` staged for import. With it, the FFI RESTORES OB's real device
    // identity + push key and the login connects WITHOUT re-registration. If the decrypt is
    // unavailable, import still falls back to a fresh identity that re-registers.
    private val LOGIN_FILES = listOf("id.plist")
    private val OPTIONAL = listOf("gsa.plist", "id_cache.plist")

    // Persistent "we already migrated from OpenBubbles" flag, so a later logout leads to a
    // fresh MANUAL sign-in rather than another auto-migration. Survives logout; reset only
    // by wiping the app's data.
    /** OpenBubbles' "Start Chats Using" preference key (Flutter prefixes it
     *  `flutter.` in the XML shape; [ObFlutterPrefs] handles that). */
    private const val KEY_DEFAULT_HANDLE = "defaultHandle"

    private const val PREFS = "smarttxt_flags"
    private const val KEY_MIGRATED = "ob_migration_done"
    private fun migrationDone(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_MIGRATED, false)
    private fun markMigrationDone(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_MIGRATED, true).apply()
    }

    data class Result(
        /** The NAC device identity (dumb + os_config.plist) was staged. false ⇒ a
         *  hard failure with no usable path → the UI shows a failure screen. */
        val ok: Boolean,
        /** The OpenBubbles login was reused too, so the app is fully registered. When
         *  false while [ok] is true, the identity is staged but the user must sign in
         *  manually (which still validates via the NAC server using the dumb). */
        val registered: Boolean = false,
        val handles: List<String> = emptyList(),
        val error: String? = null,
    )

    /**
     * True when we should offer the transfer: the user isn't already signed in,
     * the native engine is present, the device is rooted, and OpenBubbles has its
     * three required login files on disk. Logs EVERY gate, so "why didn't the
     * transfer screen show?" is answered by one line of logcat.
     */
    fun available(context: Context): Boolean {
        val registered = SmartTxtAccountStore(context).isRegistered()
        val native = RustPushBridge.NATIVE_AVAILABLE
        if (registered || !native) {
            Log.i(TAG, "available? → false  [alreadyRegistered=$registered nativeLib=$native]")
            return false
        }
        // Once we've migrated from OpenBubbles, NEVER auto-migrate again — otherwise
        // logging out just re-imports OpenBubbles on the next launch instead of letting
        // the user do a fresh manual sign-in. (Reset only by wiping the app's data.)
        if (migrationDone(context)) {
            Log.i(TAG, "available? → false  [OpenBubbles already migrated once — use manual sign-in]")
            return false
        }
        // Prove root, then probe each candidate file by READING it (canRead), NOT by
        // listing the directory. On this fleet Magisk's root context was denied
        // `dir { read }` (readdir) on another app's data dir — so a listing returned
        // nothing and every file looked "missing" — while `dir { search }` + `file
        // read` of a KNOWN path is allowed. Probing with a read is exactly what
        // [rootCopy] does to copy them, so detection matches the copy. (This used to
        // be one `su -c 'id; cat …'` to dodge a Magisk grant-persist race; the host's
        // root service is already granted and connected, so each probe is a cheap
        // call of its own.)
        val ra = SmartTxtConfig.rootAccess
        val root = ra?.available() == true
        val have = if (ra == null || !root) emptySet() else
            listOf("hw_info.plist", "dumb", "id.plist", "keystore_s.plist")
                .filter { ra.canRead("$OB_FILES/$it") }
                .toSet()
        val hw = "hw_info.plist" in have
        val dumb = "dumb" in have
        val id = "id.plist" in have
        val ks = "keystore_s.plist" in have
        // Offer the transfer whenever a rooted OpenBubbles has EITHER source of a device
        // identity. The dumb alone is sufficient (rustpush rebuilds the full identity from
        // it), so an OB install with a dumb but no hw_info still gets the transfer — it
        // just can't reuse the login and lands on manual sign-in. The dumb requirement is
        // enforced inside migrate(); id/keystore_s only matter for reusing the login.
        val available = root && (hw || dumb)
        Log.i(TAG, "available? → $available  [alreadyRegistered=$registered nativeLib=$native root=$root hostRoot=${ra != null} " +
            "hw_info=$hw dumb=$dumb id=$id keystore_s=$ks]  have=${have.sorted()}")
        return available
    }

    // ---- launch-time sweep --------------------------------------------------

    /** True for the duration of [migrate], so a concurrent [sweepOnLaunch] can't
     *  uninstall OpenBubbles out from under a transfer that is still reading its files. */
    @Volatile private var migrationInFlight = false

    /** Guards against two sweeps overlapping — [SmartTxtRepository.startBackgroundSyncIfRegistered]
     *  fires one at launcher start and the Smart Txt entry composable fires another. Only a
     *  concurrency guard: it is released after each run, so nothing is ever latched "done".
     *  An OpenBubbles that comes BACK mid-process (a rollback off the beta build, or the
     *  updater re-installing it) is caught by the next sweep, not ignored. */
    private val sweepRunning = AtomicBoolean(false)

    /**
     * Cheap, root-free "is OpenBubbles on this device at all?". `MATCH_DISABLED_COMPONENTS`
     * so an OpenBubbles that was only `pm disable-user`-ed still counts — those get escalated
     * to a real uninstall. Needs the `<package android:name="com.openbubbles.messaging"/>`
     * entry in `<queries>` to be visible at all on Android 11+.
     */
    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(OB_PKG, PackageManager.MATCH_DISABLED_COMPONENTS)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    } catch (e: Exception) {
        Log.w(TAG, "isInstalled probe failed: ${e.message}")
        false
    }

    /**
     * **Runs on EVERY Smart Txt launch**, independently of the transfer.
     *
     * [migrate] also retires OpenBubbles, but only ever gets to run when [available] says a
     * transfer is on the table — not already signed in, not already migrated once, root, OB
     * files present. That left a real hole: a device that has ALREADY migrated (or that was
     * flashed back from beta to main, which reinstalls OpenBubbles, and then returns to Smart
     * Txt) has `available() == false`, so nothing ever retired the OpenBubbles sitting right
     * there — two rustpush apps on one push identity, which is the thing the whole migration
     * exists to avoid.
     *
     * So: if OpenBubbles is installed and the transfer is NOT going to consume it, kill and
     * uninstall it now. What keeps this from eating a migration that hasn't happened yet —
     * i.e. from costing somebody their iMessage login:
     *  0. **The precondition**: retire ONLY when the user is already signed in to Smart Txt,
     *     or a transfer has already been attempted here ([migrationDone]). Someone with an
     *     OpenBubbles login and no Smart Txt login keeps their OpenBubbles, full stop.
     *  1. [migrationInFlight] — a transfer is mid-read right now.
     *  2. [available] — a transfer is still possible; [migrate] reads OB's files and retires
     *     it itself, in its own `finally`.
     *
     * Best-effort and silent: no root (or a package manager that refuses) just logs and returns false,
     * and the next launch tries again. Call it off the main thread — [sweepOnLaunch] is
     * `suspend` and hops to IO itself; [sweepOnLaunchAsync] is the fire-and-forget version
     * for non-coroutine hosts.
     *
     * @return true when OpenBubbles is gone (or was never there).
     */
    suspend fun sweepOnLaunch(context: Context): Boolean =
        withContext(Dispatchers.IO) { sweepBlocking(context.applicationContext) }

    /** Fire-and-forget [sweepOnLaunch] for callers without a coroutine scope (e.g. an
     *  Activity's `onCreate`). Returns immediately; the work happens on its own thread. */
    fun sweepOnLaunchAsync(context: Context) {
        val app = context.applicationContext
        Thread({ runCatching { sweepBlocking(app) } }, "ob-launch-sweep").start()
    }

    private fun sweepBlocking(app: Context): Boolean {
        // No native engine ⇒ this build can't hold an iMessage identity at all, so there is
        // no conflict to resolve and nothing to gain by taking the user's OpenBubbles away.
        // (Debug/mock builds, and any device where libsmarttxt_ffi.so failed to load.)
        if (!RustPushBridge.NATIVE_AVAILABLE) {
            Log.i(TAG, "launch sweep: native engine unavailable — leaving OpenBubbles alone")
            return false
        }
        // Cheap and root-free, and deliberately re-run on every entry rather than latched:
        // the whole bug this closes is OpenBubbles coming BACK after we thought it was gone.
        if (!isInstalled(app)) return true

        // ══ THE SAFETY PRECONDITION. Retire OpenBubbles ONLY when losing it costs the user
        // nothing: either Smart Txt is already signed in (they have working iMessage right
        // now), or a transfer has already been attempted on this device (migrate() reached
        // PHASE 1, so OpenBubbles has already given up everything it had). If NEITHER holds,
        // this user has an OpenBubbles login and no Smart Txt login — uninstalling would make
        // them sign in again from scratch. Stand down and let the transfer happen first;
        // migrate() retires OpenBubbles itself once it's done reading.
        //
        // This is stated POSITIVELY, on two local SharedPreferences reads, deliberately —
        // NOT inferred from available() being false. available() also returns false for
        // environmental reasons (root not granted / not connected yet, or the read probe
        // of OB's files failing on a device where an uninstall would still succeed), and a
        // never-migrated user must not lose their login to a flaky root probe.
        val registered = SmartTxtAccountStore(app).isRegistered()
        val migrated = migrationDone(app)
        if (!registered && !migrated) {
            Log.i(TAG, "launch sweep: OpenBubbles present but no transfer has been attempted and " +
                "Smart Txt is not signed in — LEAVING IT ALONE (the transfer must run first)")
            return false
        }

        if (migrationInFlight) {
            Log.i(TAG, "launch sweep: transfer in flight — leaving the retire to migrate()")
            return false
        }
        if (!sweepRunning.compareAndSet(false, true)) {
            Log.i(TAG, "launch sweep: another sweep is already running — skipping")
            return false
        }
        try {
            // A transfer is still possible: migrate() must read OB's files BEFORE anyone
            // uninstalls it, and it retires OB itself on every outcome. Stand down.
            if (available(app)) {
                Log.i(TAG, "launch sweep: OpenBubbles is still migratable — deferring to the transfer")
                return false
            }
            Log.i(TAG, "════ LAUNCH SWEEP: OpenBubbles is installed but NOT migratable " +
                "(already migrated, already signed in, or reinstalled) — retiring it now ════")
            return retireOpenBubbles()
        } finally {
            sweepRunning.set(false)
        }
    }

    /** Run the whole migration off the main thread. [onStep] surfaces a short
     *  progress label for the "Transferring…" screen. Every step is logged — the
     *  full story is:  `adb logcat -s ObMigrator:V smarttxt_ffi:V` — ending in a
     *  single `✅ MIGRATION OK` / `❌ MIGRATION FAILED` banner. */
    suspend fun migrate(context: Context, onStep: (String) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val t0 = SystemClock.elapsedRealtime()
        // Hold off the launch sweep until this finishes — it must not uninstall
        // OpenBubbles while the steps below are still reading out of it.
        migrationInFlight = true
        Log.i(TAG, "════ MIGRATION START ════ from=$OB_PKG into=${app.filesDir.absolutePath}")
        dumpObSources()
        Log.i(TAG, "Smart Txt filesDir BEFORE migration:\n${listDir(app.filesDir)}")
        val stage = File(app.cacheDir, "ob_stage").apply { deleteRecursively(); mkdirs() }
        try {
            // ══ PHASE 1 — NAC device identity. The `dumb` is the ONE hard requirement.
            //    rustpush's from_dumb_body rebuilds the WHOLE identity from it — hardware
            //    (product/serial/board/rom/mlb) AND software (version/protocol/device UUID/
            //    iCloud UA/AOSKit) — so os_config.plist is now only a verification compare,
            //    and hw_info.plist only matters for REUSING the OpenBubbles login. A device
            //    that has nothing but a dumb is a perfectly valid device: it just signs in
            //    manually instead of inheriting the session. Neither is worth failing on.
            onStep("updating smart txt…")

            // 1a. The dumb (HARD). PREFER Smart Txt's own — the launcher may already have
            //     provisioned it (filesDir/dumb) even when OpenBubbles was never installed —
            //     and only fall back to copying OpenBubbles' dumb when Smart Txt has none.
            val dumbDst = File(app.filesDir, "dumb")
            if (dumbDst.length() > 0L) {
                Log.i(TAG, "  Smart Txt already has a dumb (${dumbDst.length()}B) — keeping it (not copying OpenBubbles')")
            } else {
                val ok = rootCopy("$OB_FILES/dumb", dumbDst)
                Log.i(TAG, "  copied OpenBubbles dumb → ${dumbDst.length()}B ${if (ok && dumbDst.length() > 0) "✓" else "✗"}")
            }
            if (dumbDst.length() == 0L)
                return@withContext fail("no device dumb — neither Smart Txt nor OpenBubbles has one yet (provisioning may still be running). NAC validation can't run without it.", t0)

            // 1b. hw_info.plist (SOFT). Only the login reuse (push + identity + users) and
            //     the os_config compare consume it. Without it we still have a complete
            //     identity from the dumb — we just can't inherit OpenBubbles' session.
            val haveHwInfo = run {
                val ok = rootCopy("$OB_FILES/hw_info.plist", File(stage, "hw_info.plist"))
                val size = File(stage, "hw_info.plist").length()
                Log.i(TAG, "  copy hw_info.plist → ${size}B " +
                    if (ok && size > 0) "✓" else "✗ (no login reuse — will route to manual sign-in)")
                size > 0L
            }

            // 1c. os_config.plist (SOFT). The dumb-derived config is authoritative and
            //     self-consistent with the NAC validation data; this file is kept only so
            //     load_remote_config can diff the two. Failing here used to abort a transfer
            //     that already had everything it needed.
            if (haveHwInfo) {
                val stageRaw = RustPushNative.runCatchingNativeStageIdentity(stage.absolutePath, app.filesDir.absolutePath)
                Log.i(TAG, "  nativeStageIdentity → $stageRaw")
                val osCfg = File(app.filesDir, "os_config.plist")
                if (osCfg.length() > 0L)
                    Log.i(TAG, "  ✅ NAC identity (dumb ${dumbDst.length()}B + os_config.plist ${osCfg.length()}B)")
                else
                    Log.w(TAG, "  os_config.plist not written — continuing on the dumb alone (it is authoritative)")
            } else {
                Log.i(TAG, "  ✅ NAC identity from the dumb alone (${dumbDst.length()}B) — no os_config.plist, which is fine")
            }
            // We've committed to the OpenBubbles transfer — never auto-migrate again, so a
            // later logout goes to fresh manual sign-in instead of re-importing OpenBubbles.
            markMigrationDone(app)

            // 1d. Carry over the id CACHE (message COUNTERS — the KeyCache in id_cache.plist,
            //     read by the client from filesDir/id_cache.plist; its loader recovers the
            //     message_counter even if the rest is incompatible) and the ANISETTE machine
            //     identity (adi_pb at filesDir/anisette/state.plist), so the reused login keeps
            //     OpenBubbles' send counters and skips anisette re-provisioning. (The PUSH key
            //     = hw_info push and the ID key = id.plist are already carried into config.plist
            //     by the FFI import.) Copied straight into filesDir via a root read — neither goes
            //     through the FFI import, and both loaders fall back gracefully if absent/bad.
            val idCacheDst = File(app.filesDir, "id_cache.plist")
            if (rootCopy("$OB_FILES/id_cache.plist", idCacheDst) && idCacheDst.length() > 0)
                Log.i(TAG, "  carried counters (id_cache.plist → ${idCacheDst.length()}B) ✓")
            else Log.w(TAG, "  id_cache.plist counters NOT carried — send counters start at 0")
            //     The anisette state is NOT a straight copy: OpenBubbles keeps the
            //     provisioned ADI SPLIT across a `provisioned` sub-dict (files/anisette_test/
            //     state.plist), while our omnisette wants the single adi_pb=base64(JSON) blob.
            //     Stage OB's file, then let the FFI rebuild the blob (verbatim client_secret/
            //     mid/metadata) into filesDir/anisette/state.plist.
            val anisetteDst = File(app.filesDir, "anisette").also { it.mkdirs() }.let { File(it, "state.plist") }
            val obAnisette = File(stage, "ob_anisette_state.plist")
            if (rootCopy("$OB_FILES/anisette_test/state.plist", obAnisette) && obAnisette.length() > 0) {
                val convRaw = RustPushNative.runCatchingNativeConvertAnisette(obAnisette.absolutePath, anisetteDst.absolutePath)
                Log.i(TAG, "  nativeConvertAnisette → $convRaw")
                val conv = JSONObject(convRaw)
                if (conv.optBoolean("ok", false) && anisetteDst.length() > 0)
                    Log.i(TAG, "  carried anisette (rebuilt adi_pb ${conv.optInt("adi_pb_len", 0)}B → state.plist ${anisetteDst.length()}B) ✓")
                else Log.w(TAG, "  anisette convert failed: ${conv.optString("error", "unknown")} — will re-provision on first sign-in")
            } else Log.w(TAG, "  no OpenBubbles anisette at $OB_FILES/anisette_test/state.plist — will re-provision on first sign-in")

            Log.i(TAG, "filesDir after PHASE 1 (device identity + counters + anisette):\n${listDir(app.filesDir)}")

            // ══ PHASE 2 — reuse the OpenBubbles login → config.plist (the keystore is NOT
            //    migrated). SOFT: if it fails we KEEP the staged identity and send the user
            //    to the normal sign-in screen, which still validates through the NAC server.
            onStep("this will only take a moment…")
            val login = if (!haveHwInfo) {
                Log.w(TAG, "  no hw_info.plist — nothing to import a login FROM; manual sign-in")
                null
            } else try {
                importLogin(app, stage)
            } catch (e: Exception) {
                Log.w(TAG, "  login import crashed: ${e.message}")
                null
            }
            // ══ PHASE 2.5 — message history (ADVISORY, never fatal).
            //    Runs on BOTH PHASE 2 outcomes and BEFORE anything below, because:
            //      - the reused registration means Apple will NOT backfill these
            //        messages (it already delivered them to OpenBubbles), and
            //        retireOpenBubbles() deletes the only remaining copy in `finally`;
            //      - it must land in SQLite before markRegisteredExternally() builds the
            //        repository, or that repository restores an EMPTY store and its first
            //        debounced save writes that emptiness back over the import;
            //      - even on the manual-sign-in fallback the history is still this user's,
            //        it is still about to be deleted, and the repository merges it in
            //        whenever the sign-in completes — so there is nothing to gain by
            //        holding it back.
            //    OpenBubbles is stopped first: ObjectBox is LMDB, and copying a file that
            //    a live writer is committing into can yield a mix of old and new pages.
            runCatching {
                SmartTxtConfig.rootAccess?.forceStop(OB_PKG)
                ObHistoryImporter.importInto(app, stage, OB_DATA) { src, dst -> rootCopy(src, dst) }
            }.onFailure { Log.w(TAG, "  history import threw (migration continues): ${it.message}") }

            if (login == null) {
                Log.w(TAG, "════ ⚠️ MIGRATION → SIGN-IN: device ready, but the OpenBubbles login " +
                    "couldn't be reused — routing to manual sign-in (${SystemClock.elapsedRealtime() - t0}ms) ════")
                return@withContext Result(ok = true, registered = false)
            }
            val handles = login.optJSONArray("handles")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
            val appleId = login.optString("appleId", "")
            Log.i(TAG, "  handles=${handles.map(LogSafe::maskEmails)} appleId=${if (appleId.isBlank()) "(none)" else LogSafe.maskEmails(appleId)}")

            // ══ PHASE 3 — full success: stamp REGISTERED + pre-fill handles + go live.
            val store = SmartTxtAccountStore(app)
            store.saveAccount(SmartTxtAccount(
                appleId = appleId, identityTokenB64 = "", pushTokenB64 = "",
                lastRegisteredMs = System.currentTimeMillis(), handles = handles,
            ))
            store.markRegistered()
            if (handles.isNotEmpty()) {
                store.saveHandleSelection(enabled = handles, default = sendFromHandle(stage, handles))
            }
            Log.i(TAG, "  account store: isRegistered=${store.isRegistered()} " +
                "lastRegisteredMs=${store.lastRegisteredMs()} handlesConfigured=${store.handlesConfigured()}")

            // go live. Recent history has already been imported in PHASE 2.5, so the
            // chat list opens on real conversations rather than an empty state.
            // (OpenBubbles is retired below, in `finally`, on every outcome.)
            SmartTxtRepository.markRegisteredExternally(app)
            Log.i(TAG, "  status → REGISTERED, background connection started")

            Log.i(TAG, "════ ✅ MIGRATION OK (${SystemClock.elapsedRealtime() - t0}ms) handles=${handles.size} ════")
            Result(ok = true, registered = true, handles = handles)
        } catch (e: Exception) {
            // A crash before the identity was staged = hard failure (no usable path).
            Log.e(TAG, "════ ❌ MIGRATION CRASHED (${SystemClock.elapsedRealtime() - t0}ms) ════", e)
            Result(ok = false, error = e.message ?: "migration crashed")
        } finally {
            stage.deleteRecursively()   // never leave private keys sitting in cache
            Log.i(TAG, "  wiped staging dir")
            // Retire OpenBubbles on EVERY outcome — full success, the manual-sign-in
            // fallback, a hard failure, or a crash. Whatever happened, we have already
            // taken everything we can from OB, and leaving it installed leaves the same
            // push identity live in two apps. LAST statement in the method: the uninstall
            // wipes $OB_FILES, so nothing above it may read from OpenBubbles again.
            retireOpenBubbles()
            migrationInFlight = false
        }
    }

    /**
     * The address new messages should be sent from — OpenBubbles' "Start Chats Using"
     * setting, carried over rather than guessed.
     *
     * This matters more than it looks. Marking the handle selection configured is what
     * SKIPS the post-login picker and drops a migrating user straight into their
     * conversations — so whatever we choose here is a choice they never get asked
     * about. The old rule ("first tel:, else whatever's first") quietly got it wrong
     * for anyone whose vetted aliases are all email: a real device on 2026-08-05 had
     * `[mailto:alice@icloud.com, mailto:alice.backup@gmail.com]` and had chosen
     * the second, and the old rule would have started them sending from the first.
     *
     * Falls back to the old rule whenever the setting is missing or names an address
     * that didn't come across — never fails the migration.
     */
    private fun sendFromHandle(stage: File, handles: List<String>): String {
        val fallback = handles.firstOrNull { it.startsWith("tel:") } ?: handles.first()
        // Two shapes, because Flutter changed its backing store mid-life and shipped
        // OpenBubbles builds straddle it: 1.9-era stores the DataStore protobuf,
        // 1.15.0 the older XML (its .preferences_pb is a 125-byte stub). Read both.
        val pb = File(stage, "flutter_prefs.pb")
        val xml = File(stage, "flutter_prefs.xml")
        rootCopy("$OB_FILES/datastore/FlutterSharedPreferences.preferences_pb", pb)
        rootCopy("$OB_DATA/shared_prefs/FlutterSharedPreferences.xml", xml)
        val raw = ObFlutterPrefs.string(pb, KEY_DEFAULT_HANDLE)?.takeIf { it.isNotBlank() }
            ?: ObFlutterPrefs.string(xml, KEY_DEFAULT_HANDLE)?.takeIf { it.isNotBlank() }
        if (raw == null) {
            Log.w(TAG, "  send-from: no defaultHandle in OpenBubbles' settings " +
                "(pb=${pb.length()}B xml=${xml.length()}B) — using ${LogSafe.maskEmails(fallback)}")
            return fallback
        }
        // Exact first; then compare canonically, so a difference in how the address is
        // written ("tel:+1 404…" vs "tel:+1404…") still resolves to the same handle.
        val match = handles.firstOrNull { it.equals(raw, ignoreCase = true) }
            ?: handles.firstOrNull { Handles.canon(it) == Handles.canon(raw) }
        if (match == null) {
            Log.w(TAG, "  send-from: OpenBubbles used '${LogSafe.maskEmails(raw)}', which is not among the " +
                "migrated handles ${handles.map(LogSafe::maskEmails)} — using ${LogSafe.maskEmails(fallback)}")
            return fallback
        }
        Log.i(TAG, "  send-from: carried OpenBubbles' '${LogSafe.maskEmails(raw)}' → ${LogSafe.maskEmails(match)} (post-login picker skipped)")
        return match
    }

    /** PHASE 2: reuse OpenBubbles' existing registration → config.plist (the keystore is
     *  NOT migrated). Returns the native import JSON (handles + appleId) on success,
     *  or null if the login couldn't be repackaged (missing sources, native error, or
     *  unwritten output) — in which case the caller keeps the already-staged identity
     *  and routes the user to manual sign-in. Does NOT mark the account registered. */
    private fun importLogin(app: Context, stage: File): JSONObject? {
        for (f in LOGIN_FILES) {
            val ok = rootCopy("$OB_FILES/$f", File(stage, f))
            val size = File(stage, f).length()
            Log.i(TAG, "  copy login $f → ${size}B ${if (ok && size > 0) "✓" else "✗"}")
            if (size == 0L) { Log.w(TAG, "  login source $f missing — routing to manual sign-in"); return null }
        }
        for (f in OPTIONAL) {
            rootCopy("$OB_FILES/$f", File(stage, f))
            val size = File(stage, f).length()
            Log.i(TAG, "  copy optional $f → ${size}B ${if (size > 0) "✓" else "– absent"}")
        }
        // Decrypt OpenBubbles' keystore ON-DEVICE (as OB's uid, via app_process) and stage the
        // plaintext keystore.plist. Present ⇒ the FFI import RESTORES OB's real identity + push
        // key (no re-registration). Absent ⇒ import falls back to a fresh identity + re-register.
        val decOk = runCatching { decryptObKeystore(app, stage) }
            .getOrElse { Log.w(TAG, "  keystore decrypt threw: ${it.message}"); false }
        val stagedKs = File(stage, "keystore.plist")
        if (decOk && stagedKs.length() > 0)
            Log.i(TAG, "  ✅ staged DECRYPTED keystore.plist (${stagedKs.length()}B) — import will RESTORE identity (no re-register)")
        else
            Log.w(TAG, "  ⚠ keystore decrypt unavailable — import uses fresh identity + re-registers")
        Log.i(TAG, "  staging dir before import:\n${listDir(stage)}")
        val raw = RustPushNative.runCatchingNativeImportOpenBubbles(stage.absolutePath, app.filesDir.absolutePath)
        // Masked: this JSON carries the full Apple ID and every handle.
        Log.i(TAG, "  nativeImportOpenBubbles → ${LogSafe.maskEmails(raw)}")
        val res = JSONObject(raw)
        if (!res.optBoolean("ok", false)) {
            Log.w(TAG, "  login import failed: ${res.optString("error", "unknown")} — routing to manual sign-in")
            return null
        }
        // Only config.plist is produced. keystore.plist is intentionally NOT written from
        // OpenBubbles (encrypted/unusable) — a fresh empty keystore is created and
        // repopulated on re-registration, so we don't require it here.
        val cfg = File(app.filesDir, "config.plist")
        val good = cfg.exists() && cfg.length() > 0
        Log.i(TAG, "  wrote config.plist → ${cfg.length()}B ${if (good) "✓" else "✗ MISSING"}")
        if (!good) { Log.w(TAG, "  config.plist not written — routing to manual sign-in"); return null }
        Log.i(TAG, "  filesDir after import:\n${listDir(app.filesDir)}")
        return res
    }

    /** List a directory's entries with sizes for logging (no root; own dirs only). */
    private fun listDir(dir: File): String =
        dir.listFiles()?.sortedBy { it.name }?.joinToString("\n") { f ->
            "    ${f.name} = ${if (f.isDirectory) "<dir>" else "${f.length()}B"}"
        }?.ifEmpty { "    (empty)" } ?: "    (unreadable)"

    /** Rich diagnostic: the size of every OpenBubbles source file we might read, so a
     *  failed migration shows exactly what was present vs missing. Asks about KNOWN
     *  paths — never lists the directory — because MagiskSU denied readdir on another
     *  app's data dir (the same reason [available] probes with a read). Best-effort;
     *  never throws. */
    private fun dumpObSources() {
        val names = listOf("hw_info.plist", "dumb", "id.plist", "keystore_s.plist", "gsa.plist", "id_cache.plist", "anisette_test/state.plist")
        val out = runCatching {
            val ra = SmartTxtConfig.rootAccess ?: return@runCatching "  (no host root access)"
            names.joinToString("\n") { f ->
                val sz = ra.size("$OB_FILES/$f")
                if (sz >= 0) "  $f = ${sz}B" else "  $f = MISSING"
            }
        }.getOrElse { "  (root probe failed: ${it.message})" }
        Log.i(TAG, "OpenBubbles source files ($OB_FILES) — keystore_s.plist is probed for diagnostics only, NOT migrated:\n${out.trimEnd().ifBlank { "  (root probe returned nothing)" }}")
    }

    private fun fail(reason: String, t0: Long): Result {
        Log.e(TAG, "════ ❌ MIGRATION FAILED: $reason (${SystemClock.elapsedRealtime() - t0}ms) ════")
        return Result(ok = false, error = reason)
    }

    // ---- root helpers -------------------------------------------------------

    /** Copy a device-private file into an app-owned file (binary-safe): root opens
     *  [src] (via [SmartTxtConfig.rootAccess]) and WE write [dst], so the copy is owned
     *  by Smart Txt's uid exactly as the old `su -c cat src > dst` arranged, and its
     *  size is not bounded by a binder transaction (the ObjectBox store is many MB).
     *  Success = the source opened AND [dst] is non-empty.
     *
     *  One difference from the `cat` version, on purpose: when [src] can't be opened,
     *  [dst] is left untouched rather than truncated. The old code opened [dst] for
     *  writing before knowing whether `cat` would succeed, so a missing OpenBubbles
     *  `id_cache.plist` used to leave an EMPTY one in Smart Txt's filesDir. */
    private fun rootCopy(src: String, dst: File): Boolean {
        val ra = SmartTxtConfig.rootAccess ?: run {
            Log.w(TAG, "  rootCopy $src: no host root access")
            return false
        }
        return runCatching {
            val input = ra.openRead(src) ?: run {
                Log.w(TAG, "  rootCopy $src: not readable")
                return false
            }
            input.use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
            dst.length() > 0
        }.getOrElse { Log.w(TAG, "  rootCopy $src threw: ${it.message}"); false }
    }

    // ---- keystore decrypt (recover OB's real push/IDS keys on-device) -----------

    /** OpenBubbles' Linux uid — its AndroidKeyStore keys are owned by that uid, so the
     *  decrypt must run under it. Straight from PackageManager (OB is in the host's
     *  `<queries>`); MATCH_DISABLED_COMPONENTS so a `disable-user`-ed OB still resolves.
     *  Only app uids (>= 10000) are accepted, as the old `stat -c %u` parse did. */
    private fun resolveObUid(app: Context): Int? = try {
        app.packageManager.getApplicationInfo(OB_PKG, PackageManager.MATCH_DISABLED_COMPONENTS)
            .uid.takeIf { it >= 10000 }
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    /**
     * ══ THE ONE DELIBERATE `su` IN SMART TXT ══
     *
     * Run a command AS OpenBubbles' uid (so its hardware AndroidKeyStore key is usable).
     * Everything else in this module goes through [SmartTxtConfig.rootAccess]; this cannot.
     * AndroidKeyStore binds a key to the uid that created it — keystore2 checks the
     * CALLER's uid on every operation — so the decrypt has to execute as a process whose
     * uid IS OpenBubbles'. The host's root service runs as uid 0 and has no API that
     * borrows another app's keystore identity, and copying the key out is impossible
     * (it never leaves the TEE). Hence a real `su <uid>` exec, kept for users migrating
     * from OpenBubbles, and only for this one invocation; its staging (placing dec.jar,
     * creating and collecting the output dir) is done through rootAccess file calls.
     *
     * Global mount namespace first (so OB's /data/data path resolves), then a plain uid
     * drop. The command starts with `id`, so `uid=<uid>` in the output confirms the drop
     * actually happened.
     */
    private fun suAsUidOutput(uid: Int, cmd: String): String {
        fun once(argv: List<String>): String = runCatching {
            val p = ProcessBuilder(argv).redirectErrorStream(true).start()
            val txt = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor(); txt
        }.getOrElse { Log.w(TAG, "  suAsUid threw: ${it.message}"); "" }
        val a = once(listOf("su", "--mount-master", "$uid", "-c", cmd)); if (a.contains("uid=$uid")) return a
        val b = once(listOf("su", "$uid", "-c", cmd)); if (b.contains("uid=$uid")) return b
        return if (a.length >= b.length) a else b
    }

    /** Decrypt OpenBubbles' `keystore_s.plist` into a plaintext `keystore.plist` in `stage`, by
     *  running the bundled `dec.jar` under `app_process` AS OpenBubbles' uid. OB seals its keys
     *  with a hardware AndroidKeyStore AES key created **no-auth-required**, so on this rooted
     *  device its own uid can USE it headlessly to decrypt (the raw key never leaves the TEE).
     *  Returns true iff `stage/keystore.plist` was produced non-empty. Best-effort; never throws.
     *
     *  Where the result ends up: the FFI import copies this plaintext keystore into Smart
     *  Txt's OWN filesDir (`keystore.plist`, launcher uid) and runs rustpush's software
     *  keystore over it from then on. OpenBubbles' hardware key is used exactly once, here,
     *  and never again — nothing after the import depends on OB's uid or its TEE key. */
    private fun decryptObKeystore(app: Context, stage: File): Boolean {
        val ra = SmartTxtConfig.rootAccess ?: run { Log.w(TAG, "  decrypt: no host root access"); return false }
        val uid = resolveObUid(app) ?: run { Log.w(TAG, "  decrypt: couldn't resolve OpenBubbles uid"); return false }
        Log.i(TAG, "  decrypt: OpenBubbles uid=$uid")
        val cacheJar = File(app.cacheDir, "dec.jar")
        runCatching { app.assets.open("dec.jar").use { i -> cacheJar.outputStream().use { i.copyTo(it) } } }
            .getOrElse { Log.w(TAG, "  decrypt: bundled dec.jar missing: ${it.message}"); return false }
        val remoteJar = "/data/local/tmp/smarttxt_dec.jar"
        val remoteOut = "/data/local/tmp/smarttxt_ob_dec"
        try {
            // Place the tool where OB's uid can read it (root-owned, 0644) and a directory
            // OB's uid can write into (0777) — the old `rm -rf; cp; chmod 644; mkdir -p;
            // chmod 777`, as root-service file calls instead of a shell.
            ra.delete(remoteOut, true)
            ra.delete(remoteJar, false)
            val placed = ra.copy(cacheJar.absolutePath, remoteJar, MODE_0644)
            val outDir = ra.mkdirs(remoteOut, MODE_0777)
            Log.i(TAG, "  decrypt: staged $remoteJar=${if (placed) "${ra.size(remoteJar)}B" else "FAILED"} " +
                "outDir=${if (outDir) "ok" else "FAILED"}")
            if (!placed || !outDir) return false
            val ks = "$OB_FILES/keystore_s.plist"
            // The deliberate su exception — see [suAsUidOutput].
            val cmd = "id; CLASSPATH=$remoteJar app_process /system/bin Dec '$ks' '$remoteOut' 'keystore:software:encryptor'"
            val out = suAsUidOutput(uid, cmd)
            Log.i(TAG, "  decrypt run (uid=$uid):\n${out.trim().take(2000)}")
            return rootCopy("$remoteOut/keystore.plist", File(stage, "keystore.plist")) &&
                File(stage, "keystore.plist").length() > 0
        } finally {
            // Wipe plaintext keys + the tool off the device, on every path.
            ra.delete(remoteOut, true)
            ra.delete(remoteJar, false)
            cacheJar.delete()
        }
    }

    private const val MODE_0644 = 0b110_100_100
    private const val MODE_0777 = 0b111_111_111

    /** Stop + UNINSTALL OpenBubbles so it can't reconnect the same push identity (which
     *  would make Apple thrash both). Uninstall, not disable-user: a disabled OB is
     *  one re-enable — or one factory-reset-adjacent repair flow — away from coming back
     *  with the identity we just took, and this fleet has no reason to keep it.
     *
     *  IRREVERSIBLE, and it deletes `/data/data/$OB_PKG` — every file [migrate] reads. Only
     *  ever call it once all reads are done (it is the last statement of migrate()'s
     *  `finally`). The other caller is [sweepBlocking], which only reaches it once
     *  [available] has confirmed there is nothing left to migrate.
     *
     *  Returns true iff OpenBubbles is gone afterwards (verified by asking the package
     *  manager, as `pm path` did).
     *
     *  Escalating fallbacks, so we never leave OpenBubbles live: full uninstall (the normal
     *  case — sideloaded APK, so package AND data go), then `--user 0` (removes it for the
     *  device's only user if it turns out to be baked into the system image), then the old
     *  `disable-user`. All through [SmartTxtConfig.rootAccess]. */
    private fun retireOpenBubbles(): Boolean {
        val ra = SmartTxtConfig.rootAccess
        if (ra == null || !ra.available()) {
            Log.w(TAG, "  retire OpenBubbles: no root available — leaving it for the next launch sweep")
            return false
        }
        ra.forceStop(OB_PKG)
        // uninstall() is the full uninstall, then the user-0 fallback, verified by asking
        // whether the package is still installed — not by any status word, since the old
        // `pm` builds printed "Failure [DELETE_FAILED_...]" and still exited 0.
        val gone = ra.uninstall(OB_PKG)
        // Last resort: at least stop it running. Like the old chain, a disabled OB still
        // counts as NOT gone (it is one enable away from coming back).
        val disabled = if (gone) false else ra.disable(OB_PKG)
        Log.i(TAG, "  retire OpenBubbles: uninstalled=$gone" + if (!gone) " disabledFallback=$disabled" else "")
        return gone
    }
}
