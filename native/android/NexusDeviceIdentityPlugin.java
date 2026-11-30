package com.nexus3d.studio.test;

import android.content.Context;
import android.app.ActivityManager;
import android.os.Environment;
import android.os.StatFs;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import java.io.File;
import android.content.SharedPreferences;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.content.ContentResolver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashSet;
import java.util.Set;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Installation identity owned by Android. Existing identity state is never silently replaced. */
@CapacitorPlugin(name = "NexusDeviceIdentity")
public class NexusDeviceIdentityPlugin extends Plugin {
    private static final String PREFS = "nexus3d_device_identity";
    private static final String KEY_ALIAS = "nexus3d_device_identity_key_v1";
    private static final String ID = "installation_id";
    private static final String SECRET_IV = "credential_iv";
    private static final String SECRET_CIPHER = "credential_cipher";
    private static final String UNIQUE_CODE_IV = "unique_code_iv";
    private static final String UNIQUE_CODE_CIPHER = "unique_code_cipher";
    private static final String RECOVERY_ACK_IV = "recovery_ack_iv";
    private static final String RECOVERY_ACK_CIPHER = "recovery_ack_cipher";
    private static final String ENROLLMENT_CHALLENGE_IV = "enrollment_challenge_iv";
    private static final String ENROLLMENT_CHALLENGE_CIPHER = "enrollment_challenge_cipher";
    private static final String PENDING_RECOVERY_ID = "pending_recovery_id";
    private static final String PENDING_RECOVERY_CREDENTIAL_IV = "pending_recovery_credential_iv";
    private static final String PENDING_RECOVERY_CREDENTIAL_CIPHER = "pending_recovery_credential_cipher";
    private static final String PENDING_RECOVERY_CODE_IV = "pending_recovery_code_iv";
    private static final String PENDING_RECOVERY_CODE_CIPHER = "pending_recovery_code_cipher";
    private static final String PENDING_RECOVERY_GRANT_IV = "pending_recovery_grant_iv";
    private static final String PENDING_RECOVERY_GRANT_CIPHER = "pending_recovery_grant_cipher";
    private static final String OUTBOX = "rds_ipc_outbox_v1";
    private static final String CLOUD_OUTBOX = "rds_cloud_outbox_v1";
    private static final String CLOUD_OVERFLOW_OUTBOX = "rds_cloud_overflow_outbox_v1";
    private static final String SQLITE_MIGRATED = "rds_sqlite_outbox_migrated_v1";
    private static final String LOCAL_OUTBOX_READY = "rds_sqlite_local_retry_ready_v1";
    private static volatile RdsEventStore RDS_EVENT_STORE;
    private static final String NEXT_SEQUENCE = "rds_ipc_next_sequence_v1";
    private static final int MAX_QUEUE = 2000;
    private static final int MAX_OUTBOX_BYTES = 10 * 1024 * 1024;
    private static final int MAX_CLOUD_OUTBOX_BYTES = 10 * 1024 * 1024;
    private static final int MAX_CLOUD_PENDING_EVENTS = MAX_QUEUE * 2;
    private static final int MAX_CLOUD_PENDING_BYTES = MAX_CLOUD_OUTBOX_BYTES * 2;
    private static final int MAX_BATCH = 20;
    private static final int MAX_PAYLOAD_BYTES = 120 * 1024;
    private static final int MAX_CLOUD_PAYLOAD_BYTES = 240 * 1024;
    private static final Object CLOUD_FLUSH_LOCK = new Object();
    private static final java.util.concurrent.atomic.AtomicBoolean CLOUD_FLUSH_SCHEDULED = new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final String CONSENT = "cloud_diagnostics_consent";
    private static final String CONSENT_VERSION_KEY = "cloud_diagnostics_consent_version";
    private static final int CURRENT_CONSENT_VERSION = 3;
    private static final String REGISTERED = "registered";
    private static final String APP_VERSION = "editor_app_version";
    private static final String APP_BUILD_NUMBER = "editor_app_build_number";
    private static final String SUPABASE_URL = "https://rupftghvjmalntjoesnv.supabase.co";
    private static final String SUPABASE_KEY = "sb_publishable_t3-BF5smZ21bzc59TVrYIw_4MHGG3Dq";
    private final java.util.concurrent.ExecutorService registrationExecutor = Executors.newSingleThreadExecutor();
    private static final ScheduledExecutorService PRESENCE_EXECUTOR = Executors.newSingleThreadScheduledExecutor();
    private static final Object PRESENCE_LOCK = new Object();
    private static ScheduledFuture<?> presenceTask;
    private static ScheduledFuture<?> bridgeHeartbeatTask;
    private static volatile boolean appForeground = false;
    private static final java.util.concurrent.atomic.AtomicBoolean ENROLLMENT_PROMPT_VISIBLE = new java.util.concurrent.atomic.AtomicBoolean(false);

    @PluginMethod
    public void getOrCreateIdentity(PluginCall call) {
        try {
            cacheAppVersionMetadata(getContext().getApplicationContext());
            SharedPreferences prefs = preferences();
            if (!hasAnyIdentityState(prefs)) {
                JSObject choice = new JSObject();
                choice.put("identityRequired", true);
                choice.put("registered", false);
                choice.put("cloudConsent", hasCurrentConsent(prefs));
                call.resolve(choice);
                return;
            }
            Identity identity = loadOrCreate(getContext(), "");
            JSObject result = new JSObject();
            result.put("deviceId", identity.installationId);
            result.put("uniqueCode", identity.uniqueCode);
            boolean consent = hasCurrentConsent(prefs);
            result.put("registered", prefs.getBoolean(REGISTERED, false));
            result.put("cloudConsent", consent);
            call.resolve(result);
            registrationExecutor.execute(() -> {
                retryPendingRecoveryGrantAcknowledgement(prefs, identity.installationId);
                try {
                    RdsEventStore store = eventStore(getContext().getApplicationContext());
                    store.migrateLegacyQueues(prefs);
                    flushOutbox();
                    if (!prefs.edit().putBoolean(LOCAL_OUTBOX_READY, true).commit()) {
                        throw new IllegalStateException("Local SQLite retry readiness could not be persisted.");
                    }
                } catch (Exception queueError) {
                    android.util.Log.w("NexusDeviceIdentity", "Local Diagnostics outbox recovery deferred; SQLite events remain queued.", queueError);
                }
                if (consent && !prefs.getBoolean(REGISTERED, false)) {
                    promptForEnrollmentChallenge(identity, prefs);
                } else if (consent) {
                    flushCloudOutbox(getContext().getApplicationContext(), identity.credential);
                }
            });
        } catch (Exception error) {
            android.util.Log.e("NexusDeviceIdentity", "Identity continuity check failed; refusing to generate a replacement.", error);
            call.reject("Existing Nexus3D installation identity is incomplete or unreadable. No replacement ID was created.", error);
        }
    }

    /** First-time enrollment is created only after the user explicitly chooses New Installation. */
    @PluginMethod
    public synchronized void registerNewInstallation(PluginCall call) {
        try {
            SharedPreferences prefs = preferences();
            if (hasAnyIdentityState(prefs)) {
                throw new IllegalStateException("An installation identity already exists; refusing to replace it.");
            }
            Identity identity = loadOrCreate(getContext(), "");
            JSObject result = identityResult(identity, prefs);
            call.resolve(result);
            if (hasCurrentConsent(prefs)) promptForEnrollmentChallenge(identity, prefs);
        } catch (Exception error) {
            call.reject("Unable to register a new Nexus3D installation. Existing identity protections were preserved.", error);
        }
    }

    /** Restore is possible only with a one-time grant prepared by the signed Diagnostics APK. */
    @PluginMethod
    public void restoreExistingIdentity(PluginCall call) {
        registrationExecutor.execute(() -> restoreExistingIdentityOnWorker(call));
    }

    private synchronized void restoreExistingIdentityOnWorker(PluginCall call) {
        HttpURLConnection connection = null;
        try {
            SharedPreferences prefs = preferences();
            if (hasAnyIdentityState(prefs)) {
                throw new IllegalStateException("An installation identity already exists; refusing to overwrite it.");
            }
            String requestedId = call.getString("deviceId", "").trim().toLowerCase(java.util.Locale.ROOT);
            if (!isUuid(requestedId)) throw new IllegalArgumentException("Enter the valid existing Device ID.");
            Bundle pending = loadPendingRecoveryAttempt(prefs, requestedId);
            final String uniqueCode;
            final String grant;
            final String newCredential;
            if (pending != null) {
                uniqueCode = pending.getString("uniqueCode", "");
                grant = pending.getString("recoveryGrant", "");
                newCredential = pending.getString("newCredential", "");
            } else {
                Bundle recovery = getDiagnosticsRecoveryGrant(requestedId);
                if (recovery == null || !recovery.getBoolean("ok", false)) {
                    throw new IllegalStateException("Diagnostics did not provide a valid local recovery grant.");
                }
                String returnedId = recovery.getString("deviceId", "").toLowerCase(java.util.Locale.ROOT);
                String recoveredCode = recovery.getString("uniqueCode", "");
                String recoveredGrant = recovery.getString("recoveryGrant", "");
                long expiresAt = recovery.getLong("expiresAtEpochMs", 0L);
                if (!requestedId.equals(returnedId) || !recoveredCode.matches("(?i)^N3D-[0-9A-F]{32}$")
                        || !recoveredGrant.matches("(?i)^[0-9a-f]{64}$") || expiresAt <= System.currentTimeMillis()) {
                    throw new IllegalStateException("The Diagnostics recovery proof is invalid, expired, or belongs to another Device ID.");
                }

                byte[] secret = new byte[32];
                new SecureRandom().nextBytes(secret);
                String generatedCredential = toHex(secret);
                persistPendingRecoveryAttempt(prefs, requestedId, generatedCredential, recoveredCode, recoveredGrant);
                uniqueCode = recoveredCode;
                grant = recoveredGrant;
                newCredential = generatedCredential;
            }
            JSONObject body = new JSONObject();
            body.put("installationId", requestedId);
            body.put("recoveryGrant", grant);
            body.put("newDeviceCode", newCredential);

            URL endpoint = new URL(SUPABASE_URL + "/functions/v1/complete-device-recovery");
            connection = (HttpURLConnection) endpoint.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("apikey", SUPABASE_KEY);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
            StringBuilder responseText = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) responseText.append(line);
                }
            }
            if (status < 200 || status >= 300) {
                if (status == 410) {
                    clearPendingRecoveryAttempt(prefs);
                    throw new IllegalStateException("The recovery grant expired. Prepare a new grant in Diagnostics and retry.");
                }
                throw new IllegalStateException("Secure recovery was rejected by the Diagnostics server (HTTP " + status + ").");
            }
            JSONObject response = new JSONObject(responseText.toString());
            if (!response.optBoolean("ok", false)
                    || !requestedId.equalsIgnoreCase(response.optString("installationId", ""))
                    || !"active".equalsIgnoreCase(response.optString("status", ""))) {
                throw new IllegalStateException("The server did not confirm recovery of the selected installation.");
            }

            persistRestoredIdentity(prefs, requestedId, newCredential, uniqueCode, grant);
            // Acknowledge the local one-time grant only after the rotated credential
            // and restored identity have been durably persisted on this installation.
            if (!retryPendingRecoveryGrantAcknowledgement(prefs, requestedId)) {
                android.util.Log.w("NexusDeviceIdentity", "Recovery succeeded; Diagnostics grant acknowledgement is durably queued for retry.");
            }
            Identity restored = new Identity(requestedId, newCredential, uniqueCode);
            JSObject result = identityResult(restored, prefs);
            call.resolve(result);
            registrationExecutor.execute(() -> {
                try {
                    flushOutbox();
                    if (!prefs.edit().putBoolean(LOCAL_OUTBOX_READY, true).commit()) {
                        throw new IllegalStateException("Recovered local SQLite retry readiness could not be persisted.");
                    }
                } catch (Exception queueError) {
                    android.util.Log.w("NexusDeviceIdentity", "Recovered installation local outbox remains queued for retry.", queueError);
                }
                if (hasCurrentConsent(prefs)) {
                    if (appForeground) onAppForegroundChanged(getContext().getApplicationContext(), true);
                    flushCloudOutbox(getContext().getApplicationContext(), newCredential);
                }
            });
        } catch (Exception error) {
            android.util.Log.w("NexusDeviceIdentity", "Existing installation recovery failed closed.", error);
            call.reject("Unable to restore this installation. No replacement identity was registered.", error);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private JSObject identityResult(Identity identity, SharedPreferences prefs) {
        JSObject result = new JSObject();
        result.put("deviceId", identity.installationId);
        result.put("uniqueCode", identity.uniqueCode);
        result.put("registered", prefs.getBoolean(REGISTERED, false));
        result.put("cloudConsent", hasCurrentConsent(prefs));
        return result;
    }

    private boolean hasAnyIdentityState(SharedPreferences prefs) {
        return prefs.contains(ID) || prefs.contains(SECRET_IV) || prefs.contains(SECRET_CIPHER)
                || prefs.contains(UNIQUE_CODE_IV) || prefs.contains(UNIQUE_CODE_CIPHER)
                || prefs.contains(REGISTERED);
    }

    private Bundle getDiagnosticsRecoveryGrant(String deviceId) {
        String[] authorities = new String[] {
                "content://com.nexus3d.diagnostics.bridge",
                "content://com.nexus3d.diagnostics.debug.bridge"
        };
        Bundle extras = new Bundle();
        extras.putString("deviceId", deviceId);
        for (String authority : authorities) {
            try {
                Bundle result = getContext().getContentResolver().call(
                        Uri.parse(authority), "getRecoveryGrant", null, extras
                );
                if (result != null && result.getBoolean("ok", false)) return result;
            } catch (Exception unavailableOrRejected) {
                // Continue to the alternate Diagnostics package authority.
            }
        }
        return null;
    }

    private boolean acknowledgeDiagnosticsRecoveryGrant(String deviceId, String grant) {
        String[] authorities = new String[] {
                "content://com.nexus3d.diagnostics.bridge",
                "content://com.nexus3d.diagnostics.debug.bridge"
        };
        Bundle extras = new Bundle();
        extras.putString("deviceId", deviceId);
        extras.putString("recoveryGrant", grant);
        for (String authority : authorities) {
            try {
                Bundle result = getContext().getContentResolver().call(
                        Uri.parse(authority), "ackRecoveryGrant", null, extras
                );
                if (result != null && result.getBoolean("acknowledged", false)) return true;
            } catch (Exception unavailableOrRejected) {
                // Continue to the alternate Diagnostics package authority.
            }
        }
        return false;
    }

    private void persistPendingRecoveryAttempt(SharedPreferences prefs, String deviceId,
            String credential, String uniqueCode, String grant) throws Exception {
        SecretKey key = getOrCreateKey();
        Cipher credentialCipher = Cipher.getInstance("AES/GCM/NoPadding");
        credentialCipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] encryptedCredential = credentialCipher.doFinal(credential.getBytes(StandardCharsets.UTF_8));
        Cipher codeCipher = Cipher.getInstance("AES/GCM/NoPadding");
        codeCipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] encryptedCode = codeCipher.doFinal(uniqueCode.getBytes(StandardCharsets.UTF_8));
        Cipher grantCipher = Cipher.getInstance("AES/GCM/NoPadding");
        grantCipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] encryptedGrant = grantCipher.doFinal(grant.getBytes(StandardCharsets.UTF_8));
        boolean saved = prefs.edit()
                .putString(PENDING_RECOVERY_ID, deviceId)
                .putString(PENDING_RECOVERY_CREDENTIAL_IV, Base64.encodeToString(credentialCipher.getIV(), Base64.NO_WRAP))
                .putString(PENDING_RECOVERY_CREDENTIAL_CIPHER, Base64.encodeToString(encryptedCredential, Base64.NO_WRAP))
                .putString(PENDING_RECOVERY_CODE_IV, Base64.encodeToString(codeCipher.getIV(), Base64.NO_WRAP))
                .putString(PENDING_RECOVERY_CODE_CIPHER, Base64.encodeToString(encryptedCode, Base64.NO_WRAP))
                .putString(PENDING_RECOVERY_GRANT_IV, Base64.encodeToString(grantCipher.getIV(), Base64.NO_WRAP))
                .putString(PENDING_RECOVERY_GRANT_CIPHER, Base64.encodeToString(encryptedGrant, Base64.NO_WRAP))
                .commit();
        if (!saved) throw new IllegalStateException("Unable to securely journal the pending recovery attempt.");
    }

    private Bundle loadPendingRecoveryAttempt(SharedPreferences prefs, String requestedId) throws Exception {
        String deviceId = prefs.getString(PENDING_RECOVERY_ID, null);
        String credentialIv = prefs.getString(PENDING_RECOVERY_CREDENTIAL_IV, null);
        String credentialCipher = prefs.getString(PENDING_RECOVERY_CREDENTIAL_CIPHER, null);
        String codeIv = prefs.getString(PENDING_RECOVERY_CODE_IV, null);
        String codeCipher = prefs.getString(PENDING_RECOVERY_CODE_CIPHER, null);
        String grantIv = prefs.getString(PENDING_RECOVERY_GRANT_IV, null);
        String grantCipher = prefs.getString(PENDING_RECOVERY_GRANT_CIPHER, null);
        boolean any = deviceId != null || credentialIv != null || credentialCipher != null
                || codeIv != null || codeCipher != null || grantIv != null || grantCipher != null;
        if (!any) return null;
        if (deviceId == null || credentialIv == null || credentialCipher == null
                || codeIv == null || codeCipher == null || grantIv == null || grantCipher == null) {
            throw new IllegalStateException("Pending recovery journal is incomplete; refusing to generate a replacement credential.");
        }
        if (!deviceId.equalsIgnoreCase(requestedId)) {
            throw new IllegalStateException("A pending recovery attempt belongs to a different Device ID.");
        }
        String credential = decryptStoredValue(credentialIv, credentialCipher);
        String uniqueCode = decryptStoredValue(codeIv, codeCipher);
        String grant = decryptStoredValue(grantIv, grantCipher);
        if (!credential.matches("(?i)^[0-9a-f]{64}$")
                || !uniqueCode.matches("(?i)^N3D-[0-9A-F]{32}$")
                || !grant.matches("(?i)^[0-9a-f]{64}$")) {
            throw new IllegalStateException("Pending recovery journal failed integrity validation.");
        }
        Bundle result = new Bundle();
        result.putString("newCredential", credential);
        result.putString("uniqueCode", uniqueCode);
        result.putString("recoveryGrant", grant);
        return result;
    }

    private void clearPendingRecoveryAttempt(SharedPreferences prefs) {
        boolean cleared = prefs.edit()
                .remove(PENDING_RECOVERY_ID)
                .remove(PENDING_RECOVERY_CREDENTIAL_IV)
                .remove(PENDING_RECOVERY_CREDENTIAL_CIPHER)
                .remove(PENDING_RECOVERY_CODE_IV)
                .remove(PENDING_RECOVERY_CODE_CIPHER)
                .remove(PENDING_RECOVERY_GRANT_IV)
                .remove(PENDING_RECOVERY_GRANT_CIPHER)
                .commit();
        if (!cleared) android.util.Log.w("NexusDeviceIdentity", "Unable to clear expired pending recovery journal; it will remain fail-closed.");
    }

    private boolean retryPendingRecoveryGrantAcknowledgement(SharedPreferences prefs, String deviceId) {
        try {
            String iv = prefs.getString(RECOVERY_ACK_IV, null);
            String encrypted = prefs.getString(RECOVERY_ACK_CIPHER, null);
            if (iv == null || encrypted == null) return true;
            String grant = decryptStoredValue(iv, encrypted);
            if (!acknowledgeDiagnosticsRecoveryGrant(deviceId, grant)) return false;
            boolean cleared = prefs.edit().remove(RECOVERY_ACK_IV).remove(RECOVERY_ACK_CIPHER).commit();
            if (!cleared) android.util.Log.w("NexusDeviceIdentity", "Diagnostics acknowledged recovery, but local acknowledgement journal cleanup will retry.");
            return cleared;
        } catch (Exception error) {
            android.util.Log.w("NexusDeviceIdentity", "Unable to retry pending Diagnostics recovery acknowledgement.", error);
            return false;
        }
    }

    private void persistRestoredIdentity(SharedPreferences prefs, String deviceId,
            String credential, String uniqueCode, String recoveryGrant) throws Exception {
        SecretKey key = getOrCreateKey();
        Cipher credentialCipher = Cipher.getInstance("AES/GCM/NoPadding");
        credentialCipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] encryptedCredential = credentialCipher.doFinal(credential.getBytes(StandardCharsets.UTF_8));
        Cipher codeCipher = Cipher.getInstance("AES/GCM/NoPadding");
        codeCipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] encryptedCode = codeCipher.doFinal(uniqueCode.getBytes(StandardCharsets.UTF_8));
        Cipher grantCipher = Cipher.getInstance("AES/GCM/NoPadding");
        grantCipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] encryptedGrant = grantCipher.doFinal(recoveryGrant.getBytes(StandardCharsets.UTF_8));
        boolean saved = prefs.edit()
                .putString(ID, deviceId)
                .putString(SECRET_IV, Base64.encodeToString(credentialCipher.getIV(), Base64.NO_WRAP))
                .putString(SECRET_CIPHER, Base64.encodeToString(encryptedCredential, Base64.NO_WRAP))
                .putString(UNIQUE_CODE_IV, Base64.encodeToString(codeCipher.getIV(), Base64.NO_WRAP))
                .putString(UNIQUE_CODE_CIPHER, Base64.encodeToString(encryptedCode, Base64.NO_WRAP))
                .putString(RECOVERY_ACK_IV, Base64.encodeToString(grantCipher.getIV(), Base64.NO_WRAP))
                .putString(RECOVERY_ACK_CIPHER, Base64.encodeToString(encryptedGrant, Base64.NO_WRAP))
                .remove(PENDING_RECOVERY_ID)
                .remove(PENDING_RECOVERY_CREDENTIAL_IV)
                .remove(PENDING_RECOVERY_CREDENTIAL_CIPHER)
                .remove(PENDING_RECOVERY_CODE_IV)
                .remove(PENDING_RECOVERY_CODE_CIPHER)
                .remove(PENDING_RECOVERY_GRANT_IV)
                .remove(PENDING_RECOVERY_GRANT_CIPHER)
                .putBoolean(REGISTERED, true)
                .commit();
        if (!saved) throw new IllegalStateException("Unable to persist the restored identity securely.");
    }


    /**
     * New cloud registrations require a one-time Owner Admin challenge. The
     * challenge is encrypted with the installation Keystore key and never logged.
     */
    private void promptForEnrollmentChallenge(Identity identity, SharedPreferences prefs) {
        if (!hasCurrentConsent(prefs) || prefs.getBoolean(REGISTERED, false)) return;
        String savedIv = prefs.getString(ENROLLMENT_CHALLENGE_IV, null);
        String savedCipher = prefs.getString(ENROLLMENT_CHALLENGE_CIPHER, null);
        if (savedIv != null && savedCipher != null) {
            registrationExecutor.execute(() -> registerWithBackend(identity));
            return;
        }
        if ((savedIv == null) != (savedCipher == null)) {
            prefs.edit().remove(ENROLLMENT_CHALLENGE_IV).remove(ENROLLMENT_CHALLENGE_CIPHER).commit();
        }
        if (!ENROLLMENT_PROMPT_VISIBLE.compareAndSet(false, true)) return;
        android.app.Activity activity = getActivity();
        if (activity == null || activity.isFinishing()) {
            ENROLLMENT_PROMPT_VISIBLE.set(false);
            return;
        }
        activity.runOnUiThread(() -> {
            if (activity.isFinishing()) {
                ENROLLMENT_PROMPT_VISIBLE.set(false);
                return;
            }
            android.widget.LinearLayout content = new android.widget.LinearLayout(activity);
            content.setOrientation(android.widget.LinearLayout.VERTICAL);
            int padding = (int) (18 * activity.getResources().getDisplayMetrics().density);
            content.setPadding(padding, padding / 2, padding, 0);

            android.widget.TextView instructions = new android.widget.TextView(activity);
            instructions.setText("This new installation needs a one-time Owner Admin enrollment challenge before cloud registration. Copy the Installation ID below, open Nexus3D Diagnostics and issue a challenge for this exact ID. Copy that challenge, return here and paste it below. The challenge expires in 10 minutes.");
            content.addView(instructions);

            android.widget.TextView installationLabel = new android.widget.TextView(activity);
            installationLabel.setText("Installation ID: " + identity.installationId);
            installationLabel.setPadding(0, padding, 0, padding / 2);
            content.addView(installationLabel);

            android.widget.Button copyInstallationId = new android.widget.Button(activity);
            copyInstallationId.setText("Copy Installation ID");
            copyInstallationId.setOnClickListener(view -> {
                android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                        activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                            "Nexus3D Installation ID", identity.installationId));
                    android.widget.Toast.makeText(activity, "Installation ID copied.", android.widget.Toast.LENGTH_SHORT).show();
                }
            });
            content.addView(copyInstallationId);

            android.widget.EditText challengeInput = new android.widget.EditText(activity);
            challengeInput.setSingleLine(true);
            challengeInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            challengeInput.setHint("48-character Owner Admin challenge");
            challengeInput.setSelectAllOnFocus(true);
            content.addView(challengeInput);

            android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(activity)
                    .setTitle("Owner Admin Enrollment Required")
                    .setView(content)
                    .setPositiveButton("Verify & Register", null)
                    .setNegativeButton("Not now", (d, which) -> { })
                    .create();
            dialog.setOnDismissListener(d -> ENROLLMENT_PROMPT_VISIBLE.set(false));
            dialog.setOnShowListener(ignored -> dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                String challenge = challengeInput.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
                if (!challenge.matches("(?i)^[0-9a-f]{48}$")) {
                    challengeInput.setError("Enter the valid 48-character challenge.");
                    return;
                }
                try {
                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
                    byte[] encrypted = cipher.doFinal(challenge.getBytes(StandardCharsets.UTF_8));
                    boolean saved = prefs.edit()
                            .putString(ENROLLMENT_CHALLENGE_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                            .putString(ENROLLMENT_CHALLENGE_CIPHER, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                            .commit();
                    if (!saved) throw new IllegalStateException("Unable to securely save the enrollment challenge.");
                    dialog.dismiss();
                    registrationExecutor.execute(() -> registerWithBackend(identity));
                } catch (Exception error) {
                    android.widget.Toast.makeText(activity,
                            "Enrollment challenge could not be saved securely. Cloud registration remains pending.",
                            android.widget.Toast.LENGTH_LONG).show();
                    android.util.Log.w("NexusDeviceIdentity", "Enrollment challenge persistence failed.", error);
                }
            }));
            dialog.show();
        });
    }

    /**
     * Cloud enrollment is strictly opt-in. The installation UUID and credential
     * remain native-only; no request is sent until the user taps Allow.
     */
    @PluginMethod
    public void requestCloudConsent(PluginCall call) {
        SharedPreferences prefs = preferences();
        if (prefs.getBoolean("consent_decided", false) && !prefs.getBoolean(CONSENT, false)) {
            prefs.edit().putInt(CONSENT_VERSION_KEY, CURRENT_CONSENT_VERSION).commit();
            JSObject result = new JSObject();
            result.put("enabled", false);
            result.put("alreadyDecided", true);
            call.resolve(result);
            return;
        }
        if (prefs.getBoolean("consent_decided", false) && prefs.getInt(CONSENT_VERSION_KEY, 0) >= CURRENT_CONSENT_VERSION) {
            boolean enabled = prefs.getBoolean(CONSENT, false);
            if (enabled) {
                try {
                    Identity identity = loadOrCreate(getContext(), "");
                    if (!prefs.getBoolean(REGISTERED, false)) {
                        promptForEnrollmentChallenge(identity, prefs);
                    } else {
                        scheduleCloudOutboxFlush();
                        if (appForeground) onAppForegroundChanged(getContext().getApplicationContext(), true);
                    }
                } catch (Exception error) {
                    android.util.Log.w("NexusDeviceIdentity", "Registration or cloud sync retry deferred.", error);
                }
            }
            JSObject result = new JSObject();
            result.put("enabled", enabled);
            result.put("alreadyDecided", true);
            call.resolve(result);
            return;
        }
        getActivity().runOnUiThread(() -> new android.app.AlertDialog.Builder(getActivity())
            .setTitle("Nexus3D Device Diagnostics")
            .setMessage("Allow Nexus3D Editor to register a random installation ID with Nexus3D Diagnostics and share technical details: device manufacturer/model, CPU and GPU identifiers, Android version, total RAM, data-partition storage capacity, Editor app version/build, foreground/background presence and last-active timestamps, plus RDS diagnostic events. RDS events may include tool and control labels, interaction metadata, object names or IDs, scene hierarchy references, and camera/runtime performance measurements when you enable Run Analysis. Project files, mesh geometry, textures, saved scenes, contacts, GPS, IMEI and personal account data are not uploaded by this diagnostics event sync. Registration is separate from your Diagnostics account login.")
            .setPositiveButton("Allow", (dialog, which) -> {
                prefs.edit().putBoolean(CONSENT, true).putBoolean("consent_decided", true).putInt(CONSENT_VERSION_KEY, CURRENT_CONSENT_VERSION).commit();
                try {
                    Identity identity = loadOrCreate(getContext(), "");
                    if (!prefs.getBoolean(REGISTERED, false)) {
                        promptForEnrollmentChallenge(identity, prefs);
                    } else {
                        scheduleCloudOutboxFlush();
                        if (appForeground) onAppForegroundChanged(getContext().getApplicationContext(), true);
                    }
                } catch (Exception error) {
                    android.util.Log.w("NexusDeviceIdentity", "Registration or cloud sync deferred.", error);
                }
                JSObject result = new JSObject();
                result.put("enabled", true);
                result.put("alreadyDecided", false);
                call.resolve(result);
            })
            .setNegativeButton("Not now", (dialog, which) -> {
                prefs.edit().putBoolean(CONSENT, false).putBoolean("consent_decided", true).putInt(CONSENT_VERSION_KEY, CURRENT_CONSENT_VERSION).commit();
                JSObject result = new JSObject();
                result.put("enabled", false);
                result.put("alreadyDecided", false);
                call.resolve(result);
            })
            .setCancelable(false)
            .show());
    }

    private void registerWithBackend(Identity identity) {
        if (!hasCurrentConsent(preferences())) return;
        HttpURLConnection connection = null;
        try {
            Context context = getContext().getApplicationContext();
            android.content.pm.PackageInfo packageInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long versionCode = android.os.Build.VERSION.SDK_INT >= 28
                    ? packageInfo.getLongVersionCode() : packageInfo.versionCode;
            cacheAppVersionMetadata(context);
            JSONObject body = new JSONObject();
            body.put("installationId", identity.installationId);
            body.put("deviceCode", identity.credential);
            String challengeIv = preferences().getString(ENROLLMENT_CHALLENGE_IV, null);
            String challengeCipher = preferences().getString(ENROLLMENT_CHALLENGE_CIPHER, null);
            if ((challengeIv == null) != (challengeCipher == null)) {
                throw new IllegalStateException("Partial encrypted enrollment challenge state detected.");
            }
            if (challengeIv != null) {
                String enrollmentChallenge = decryptStoredValue(challengeIv, challengeCipher);
                if (enrollmentChallenge == null || !enrollmentChallenge.matches("(?i)^[0-9a-f]{48}$")) {
                    throw new IllegalStateException("Stored Owner Admin enrollment challenge failed integrity validation.");
                }
                body.put("enrollmentChallenge", enrollmentChallenge);
            }
            body.put("appVersion", packageInfo.versionName == null ? "unknown" : packageInfo.versionName);
            body.put("buildNumber", versionCode);
            body.put("versionCode", versionCode);
            body.put("deviceInfo", collectDeviceInfo(context));

            URL endpoint = new URL(SUPABASE_URL + "/functions/v1/auto-register-device");
            connection = (HttpURLConnection) endpoint.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("apikey", SUPABASE_KEY);
            connection.setRequestProperty("Authorization", "Bearer " + SUPABASE_KEY);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
            StringBuilder responseText = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) responseText.append(line);
                }
            }
            if (status >= 200 && status < 300) {
                JSONObject response = new JSONObject(responseText.toString());
                String returnedId = response.optString("deviceId", "").toLowerCase(java.util.Locale.ROOT);
                if (!identity.installationId.equalsIgnoreCase(returnedId)
                        || !response.optBoolean("registered", false)
                        || !"active".equalsIgnoreCase(response.optString("status", ""))) {
                    throw new IllegalStateException("Registration response did not confirm the canonical ACTIVE installation.");
                }
                if (!preferences().edit()
                        .putBoolean(REGISTERED, true)
                        .remove(ENROLLMENT_CHALLENGE_IV)
                        .remove(ENROLLMENT_CHALLENGE_CIPHER)
                        .commit()) {
                    throw new IllegalStateException("Unable to persist registration state.");
                }
                if (appForeground) onAppForegroundChanged(context, true);
                try {
                    flushOutbox();
                    if (!preferences().edit().putBoolean(LOCAL_OUTBOX_READY, true).commit()) {
                        throw new IllegalStateException("Registered local SQLite retry readiness could not be persisted.");
                    }
                } catch (Exception queueError) {
                    android.util.Log.w("NexusDeviceIdentity", "Local Diagnostics outbox retry deferred after registration.", queueError);
                }
                flushCloudOutbox(context, identity.credential);
            } else {
                if (status == 403 && responseText.toString().contains("owner_admin_enrollment_challenge_required_or_invalid")) {
                    preferences().edit()
                            .remove(ENROLLMENT_CHALLENGE_IV)
                            .remove(ENROLLMENT_CHALLENGE_CIPHER)
                            .commit();
                    android.util.Log.w("NexusDeviceIdentity", "Owner Admin enrollment challenge expired or was invalid; requesting a fresh challenge.");
                    promptForEnrollmentChallenge(identity, preferences());
                } else {
                    android.util.Log.w("NexusDeviceIdentity", "Automatic registration deferred: HTTP " + status);
                }
            }
        } catch (Exception error) {
            android.util.Log.w("NexusDeviceIdentity", "Automatic registration deferred; canonical identity retained.", error);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void cacheAppVersionMetadata(Context context) {
        try {
            android.content.pm.PackageInfo packageInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long versionCode = android.os.Build.VERSION.SDK_INT >= 28
                    ? packageInfo.getLongVersionCode() : packageInfo.versionCode;
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(APP_VERSION, packageInfo.versionName == null ? "unknown" : packageInfo.versionName)
                    .putLong(APP_BUILD_NUMBER, versionCode)
                    .apply();
        } catch (Exception error) {
            android.util.Log.w("NexusDeviceIdentity", "Unable to refresh Editor version metadata.", error);
        }
    }

    private static boolean hasCurrentConsent(SharedPreferences prefs) {
        return prefs.getBoolean(CONSENT, false)
                && prefs.getInt(CONSENT_VERSION_KEY, 0) >= CURRENT_CONSENT_VERSION;
    }

    private static JSONObject collectDeviceInfo(Context context) {
        JSONObject info = new JSONObject();
        try { info.put("manufacturer", Build.MANUFACTURER == null ? "" : Build.MANUFACTURER); } catch (Exception ignored) {}
        try { info.put("model", Build.MODEL == null ? "" : Build.MODEL); } catch (Exception ignored) {}
        try { info.put("androidVersion", Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE); } catch (Exception ignored) {}
        try {
            String cpu = "";
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new java.io.FileInputStream("/proc/cpuinfo"), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String lower = line.toLowerCase(java.util.Locale.ROOT);
                    if (lower.startsWith("hardware") || lower.startsWith("model name") || lower.startsWith("processor")) {
                        int colon = line.indexOf(':');
                        if (colon >= 0 && line.substring(colon + 1).trim().length() > 2) { cpu = line.substring(colon + 1).trim(); if (lower.startsWith("hardware") || lower.startsWith("model name")) break; }
                    }
                }
            } catch (Exception ignored) {}
            if (cpu.isEmpty()) cpu = Build.HARDWARE + " (" + (Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown ABI") + ")";
            info.put("cpu", cpu);
        } catch (Exception ignored) {}
        try {
            String gpu = "";
            EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            if (display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, version, 0, version, 1)) {
                int[] configAttrs = {EGL14.EGL_RENDERABLE_TYPE, 4, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE};
                EGLConfig[] configs = new EGLConfig[1]; int[] count = new int[1];
                if (EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
                    int[] contextAttrs = {0x3098, 2, EGL14.EGL_NONE};
                    EGLContext glContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, contextAttrs, 0);
                    int[] surfaceAttrs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
                    EGLSurface surface = EGL14.eglCreatePbufferSurface(display, configs[0], surfaceAttrs, 0);
                    if (glContext != EGL14.EGL_NO_CONTEXT && surface != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, surface, surface, glContext)) {
                        String renderer = GLES20.glGetString(GLES20.GL_RENDERER);
                        if (renderer != null) gpu = renderer;
                    }
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
                    if (glContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, glContext);
                }
                EGL14.eglTerminate(display);
            }
            info.put("gpu", gpu);
        } catch (Exception error) { try { info.put("gpu", "Unavailable"); } catch (Exception ignored) {} }
        try {
            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager != null) { manager.getMemoryInfo(memory); info.put("ramBytes", memory.totalMem); }
        } catch (Exception ignored) {}
        try {
            StatFs storage = new StatFs(Environment.getDataDirectory().getAbsolutePath());
            info.put("romBytes", storage.getTotalBytes());
        } catch (Exception ignored) {}
        return info;
    }

    /** Presence is sent only after consent and confirmed ACTIVE registration. */
    public static void onAppForegroundChanged(Context suppliedContext, boolean foreground) {
        Context context = suppliedContext.getApplicationContext();
        synchronized (PRESENCE_LOCK) {
            appForeground = foreground;
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (foreground) {
                if (bridgeHeartbeatTask == null || bridgeHeartbeatTask.isCancelled() || bridgeHeartbeatTask.isDone()) {
                    bridgeHeartbeatTask = PRESENCE_EXECUTOR.scheduleAtFixedRate(
                        () -> { sendBridgeHeartbeat(context); retryLocalOutbox(context); }, 0, 30, TimeUnit.SECONDS
                    );
                }
            } else if (bridgeHeartbeatTask != null) {
                bridgeHeartbeatTask.cancel(false);
                bridgeHeartbeatTask = null;
            }
            if (!hasCurrentConsent(prefs) || !prefs.getBoolean(REGISTERED, false)) return;
            if (foreground) {
                if (presenceTask != null && !presenceTask.isCancelled() && !presenceTask.isDone()) return;
                presenceTask = PRESENCE_EXECUTOR.scheduleAtFixedRate(
                    () -> sendPresence(context, "online"), 0, 45, TimeUnit.SECONDS
                );
            } else {
                if (presenceTask != null) {
                    presenceTask.cancel(false);
                    presenceTask = null;
                }
                PRESENCE_EXECUTOR.execute(() -> sendPresence(context, "offline"));
            }
        }
    }

    /** Authenticated local IPC heartbeat; independent of cloud-consent and cloud presence. */
    private static void sendBridgeHeartbeat(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String deviceId = prefs.getString(ID, null);
        if (deviceId == null) return;
        Bundle extras = new Bundle();
        extras.putString("deviceId", deviceId);
        String[] authorities = new String[] {
            "content://com.nexus3d.diagnostics.bridge",
            "content://com.nexus3d.diagnostics.debug.bridge"
        };
        for (String authority : authorities) {
            try {
                Bundle response = context.getContentResolver().call(Uri.parse(authority), "ping", null, extras);
                if (response != null && response.getBoolean("ok", false)) return;
            } catch (Exception unavailableOrRejected) {
                // Try the alternate installed Diagnostics package.
            }
        }
    }

    private static void sendPresence(Context context, String state) {
        HttpURLConnection connection = null;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!hasCurrentConsent(prefs) || !prefs.getBoolean(REGISTERED, false)) return;
            String installationId = prefs.getString(ID, null);
            String iv = prefs.getString(SECRET_IV, null);
            String encrypted = prefs.getString(SECRET_CIPHER, null);
            if (installationId == null || iv == null || encrypted == null) return;

            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            SecretKey key = (SecretKey) store.getKey(KEY_ALIAS, null);
            if (key == null) return;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key,
                new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
            String credential = new String(
                cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)),
                StandardCharsets.UTF_8
            );
            if (credential.length() != 64) return;

            JSONObject body = new JSONObject();
            body.put("installationId", installationId);
            body.put("deviceCode", credential);
            body.put("state", state);

            // Send live installed-app and device metadata with every authenticated
            // presence update so upgrades and device changes refresh the same record.
            android.content.pm.PackageInfo packageInfo =
                context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long versionCode = android.os.Build.VERSION.SDK_INT >= 28
                ? packageInfo.getLongVersionCode() : packageInfo.versionCode;
            prefs.edit().putString(APP_VERSION, packageInfo.versionName == null ? "unknown" : packageInfo.versionName)
                .putLong(APP_BUILD_NUMBER, versionCode).apply();
            body.put("appVersion", packageInfo.versionName == null ? "unknown" : packageInfo.versionName);
            body.put("buildNumber", versionCode);
            body.put("versionCode", versionCode);
            body.put("deviceInfo", collectDeviceInfo(context));
            URL endpoint = new URL(SUPABASE_URL + "/functions/v1/device-presence");
            connection = (HttpURLConnection) endpoint.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(10000);
            connection.setRequestProperty("apikey", SUPABASE_KEY);
            connection.setRequestProperty("Authorization", "Bearer " + SUPABASE_KEY);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                android.util.Log.w("NexusDeviceIdentity", "Presence update deferred: HTTP " + status);
            } else {
                flushCloudOutbox(context, credential);
            }
        } catch (Exception error) {
            android.util.Log.w("NexusDeviceIdentity", "Presence update deferred; no identity was changed.", error);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** Accept RDS events only after one SQLite transaction durably records every required delivery. */
    @PluginMethod
    public synchronized void enqueueRdsEvents(PluginCall call) {
        try {
            String deviceId = call.getString("deviceId", "");
            if (!isUuid(deviceId)) throw new IllegalArgumentException("Canonical installation UUID is required.");
            JSONArray incoming = new JSONArray(call.getString("eventsJson", "[]"));
            SharedPreferences prefs = preferences();
            boolean cloudConsent = hasCurrentConsent(prefs);
            RdsEventStore store = eventStore(getContext().getApplicationContext());
            store.migrateLegacyQueues(prefs);
            JSONArray prepared = new JSONArray();
            for (int i = 0; i < incoming.length(); i++) {
                prepared.put(toBridgeEvent(incoming.getJSONObject(i), deviceId, prefs));
            }
            int accepted = store.enqueue(prepared, cloudConsent);
            int acknowledged = flushOutbox();
            if (!prefs.edit().putBoolean(LOCAL_OUTBOX_READY, true).commit()) {
                throw new IllegalStateException("Local SQLite retry readiness could not be persisted.");
            }
            int pending = store.pendingCount(RdsEventStore.CHANNEL_IPC);
            if (cloudConsent) scheduleCloudOutboxFlush();
            int cloudPending = store.pendingCount(RdsEventStore.CHANNEL_CLOUD);
            JSObject result = new JSObject();
            result.put("accepted", accepted);
            result.put("acknowledged", acknowledged);
            result.put("pending", pending);
            result.put("cloudPending", cloudPending);
            result.put("cloudConsent", cloudConsent);
            result.put("cloudQueueFull", false);
            result.put("cloudQueuePersisted", cloudConsent);
            result.put("durableStore", "sqlite");
            call.resolve(result);
        } catch (Exception error) {
            android.util.Log.w("NexusDeviceIdentity", "RDS event batch was not accepted or delivered; durable pending events were retained.", error);
            call.reject("Unable to durably enqueue or deliver RDS diagnostics events.", error);
        }
    }

    @PluginMethod
    public synchronized void flushRdsOutbox(PluginCall call) {
        try {
            int acknowledged = flushOutbox();
            if (!preferences().edit().putBoolean(LOCAL_OUTBOX_READY, true).commit()) {
                throw new IllegalStateException("Local SQLite retry readiness could not be persisted.");
            }
            boolean cloudConsent = hasCurrentConsent(preferences());
            if (cloudConsent) scheduleCloudOutboxFlush();
            RdsEventStore store = eventStore(getContext().getApplicationContext());
            JSObject result = new JSObject();
            result.put("acknowledged", acknowledged);
            result.put("pending", store.pendingCount(RdsEventStore.CHANNEL_IPC));
            result.put("cloudPending", store.pendingCount(RdsEventStore.CHANNEL_CLOUD));
            result.put("cloudConsent", cloudConsent);
            result.put("durableStore", "sqlite");
            call.resolve(result);
        } catch (Exception error) {
            call.reject("Diagnostics IPC outbox flush failed; pending events were retained.", error);
        }
    }

    private JSONObject toBridgeEvent(JSONObject source, String deviceId, SharedPreferences prefs) throws Exception {
        long sequence = prefs.getLong(NEXT_SEQUENCE, 1L);
        if (!prefs.edit().putLong(NEXT_SEQUENCE, sequence + 1L).commit()) throw new IllegalStateException("Unable to persist IPC sequence.");
        String tool = source.optString("tool", "RDS");
        String normalizedTool = tool.trim().toUpperCase(java.util.Locale.ROOT);
        String sourceName;
        switch (normalizedTool) {
            case "LOGCAT": sourceName = "RDS_LOGCAT"; break;
            case "RIT TRACE": sourceName = "RIT_TRACE"; break;
            case "WEBGL / SHADER": sourceName = "WEBGL_SHADER"; break;
            case "SHADOW MAPS": sourceName = "SHADOW_MAPS"; break;
            case "MATERIALS & TEXTURES": sourceName = "MATERIALS_TEXTURES"; break;
            case "DFI CORE": sourceName = "DFI_CORE"; break;
            case "MESH DFI": sourceName = "MESH_DFI"; break;
            case "ROOT CAUSE": sourceName = "ROOT_CAUSE"; break;
            case "SOURCE AUDIT": sourceName = "SOURCE_AUDIT"; break;
            case "REPORTS": sourceName = "REPORTS"; break;
            default: sourceName = "RUNTIME"; break;
        }
        String level = source.optString("level", "INFO").toUpperCase(java.util.Locale.ROOT);
        if (!level.matches("VERBOSE|DEBUG|INFO|WARN|ERROR|FATAL")) level = "INFO";
        String title = source.optString("event", source.optString("message", "RDS event"));
        String rawDetails = source.optJSONObject("details") != null
                ? source.optJSONObject("details").toString() : source.optString("details", "");
        JSONObject detailsEnvelope = new JSONObject();
        detailsEnvelope.put("deviceId", deviceId);
        detailsEnvelope.put("appVersion", prefs.getString(APP_VERSION, "unknown"));
        detailsEnvelope.put("buildNumber", source.optLong("buildNumber", prefs.getLong(APP_BUILD_NUMBER, 0L)));
        int payloadLength = rawDetails.length();
        String details = "";
        while (true) {
            detailsEnvelope.put("eventDetails", rawDetails.substring(0, payloadLength));
            details = detailsEnvelope.toString();
            if (details.length() <= 24000 || payloadLength == 0) break;
            payloadLength = Math.max(0, payloadLength - (details.length() - 24000));
        }
        JSONObject event = new JSONObject();
        String originalEventId = source.optString("id", "");
        event.put("eventId", isUuid(originalEventId) ? originalEventId : UUID.randomUUID().toString());
        event.put("deviceId", deviceId);
        event.put("uniqueCode", getOrCreateUniqueCode(prefs));
        event.put("sequence", sequence);
        event.put("schemaVersion", 1);
        event.put("source", sourceName);
        event.put("severity", level);
        event.put("title", title.length() > 240 ? title.substring(0, 240) : title);
        event.put("details", details.length() > 24000 ? details.substring(0, 24000) : details);
        event.put("sessionId", source.optString("sessionId", "UNASSIGNED_SESSION"));
        event.put("timestampEpochMs", source.optLong("timestampEpochMs", System.currentTimeMillis()));
        return event;
    }

    private int flushOutbox() throws Exception {
        SharedPreferences prefs = preferences();
        RdsEventStore store = eventStore(getContext().getApplicationContext());
        store.migrateLegacyQueues(prefs);
        String uniqueCode = getOrCreateUniqueCode(prefs);
        store.ensureUniqueCode(uniqueCode);
        int totalAcknowledged = 0;
        int consecutiveUnacknowledged = 0;
        String[] authorities = new String[] {
                "content://com.nexus3d.diagnostics.bridge",
                "content://com.nexus3d.diagnostics.debug.bridge"
        };
        while (store.pendingCount(RdsEventStore.CHANNEL_IPC) > 0) {
            int passLimit = store.pendingCount(RdsEventStore.CHANNEL_IPC);
            JSONArray batch = store.readPending(RdsEventStore.CHANNEL_IPC, MAX_BATCH, MAX_PAYLOAD_BYTES);
            if (batch.length() == 0) break;
            Bundle response = callDiagnosticsProvider(batch, authorities);
            if (response == null && batch.length() > 1) {
                response = callDiagnosticsProvider(new JSONArray().put(batch.getJSONObject(0)), authorities);
            }
            Set<String> submittedIds = new HashSet<>();
            for (int i = 0; i < batch.length(); i++) {
                submittedIds.add(batch.getJSONObject(i).optString("eventId"));
            }
            Set<String> acknowledgedIds = new HashSet<>();
            if (response != null && response.getBoolean("ok", false)) {
                java.util.ArrayList<String> ack = response.getStringArrayList("acknowledgedEventIds");
                if (ack != null) acknowledgedIds.addAll(ack);
            }
            acknowledgedIds.retainAll(submittedIds);
            int removed = store.acknowledge(RdsEventStore.CHANNEL_IPC, acknowledgedIds);
            if (removed > 0) {
                totalAcknowledged += removed;
                consecutiveUnacknowledged = 0;
                continue;
            }
            String headId = batch.getJSONObject(0).optString("eventId", "");
            if (!headId.isEmpty()) store.incrementIpcRetry(headId);
            consecutiveUnacknowledged++;
            if (consecutiveUnacknowledged >= passLimit) break;
        }
        return totalAcknowledged;
    }

    private Bundle callDiagnosticsProvider(JSONArray batch, String[] authorities) {
        return callDiagnosticsProvider(getContext(), batch, authorities);
    }

    private static Bundle callDiagnosticsProvider(Context context, JSONArray batch, String[] authorities) {
        Bundle extras = new Bundle();
        extras.putString("eventsJson", batch.toString());
        for (String authority : authorities) {
            try {
                Bundle response = context.getContentResolver().call(
                        Uri.parse(authority), "ingestBatch", null, extras
                );
                if (response != null && response.getBoolean("ok", false)) return response;
            } catch (Exception unavailableOrRejected) {
                // Try the alternate installed package, then retain the durable event if unavailable.
            }
        }
        return null;
    }

    /** Retry the local Diagnostics channel while the Editor is foregrounded, including after restart. */
    private static void retryLocalOutbox(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!prefs.getBoolean(LOCAL_OUTBOX_READY, false)) return;
            RdsEventStore store = eventStore(context.getApplicationContext());
            store.migrateLegacyQueues(prefs);
            String[] authorities = new String[] {
                    "content://com.nexus3d.diagnostics.bridge",
                    "content://com.nexus3d.diagnostics.debug.bridge"
            };
            while (store.pendingCount(RdsEventStore.CHANNEL_IPC) > 0) {
                JSONArray batch = store.readPending(RdsEventStore.CHANNEL_IPC, MAX_BATCH, MAX_PAYLOAD_BYTES);
                if (batch.length() == 0) return;
                Bundle response = callDiagnosticsProvider(context, batch, authorities);
                if (response == null && batch.length() > 1) {
                    response = callDiagnosticsProvider(context,
                            new JSONArray().put(batch.getJSONObject(0)), authorities);
                }
                Set<String> submitted = new HashSet<>();
                for (int i = 0; i < batch.length(); i++) {
                    submitted.add(batch.getJSONObject(i).optString("eventId"));
                }
                Set<String> acknowledged = new HashSet<>();
                if (response != null && response.getBoolean("ok", false)) {
                    java.util.ArrayList<String> ids = response.getStringArrayList("acknowledgedEventIds");
                    if (ids != null) acknowledged.addAll(ids);
                }
                acknowledged.retainAll(submitted);
                if (store.acknowledge(RdsEventStore.CHANNEL_IPC, acknowledged) == 0) {
                    String headId = batch.getJSONObject(0).optString("eventId", "");
                    if (!headId.isEmpty()) store.incrementIpcRetry(headId);
                    return;
                }
            }
        } catch (Exception error) {
            android.util.Log.w("NexusDeviceIdentity", "Local Diagnostics retry deferred; SQLite events remain queued.", error);
        }
    }

    private void scheduleCloudOutboxFlush() {
        if (!CLOUD_FLUSH_SCHEDULED.compareAndSet(false, true)) return;
        Context context = getContext().getApplicationContext();
        registrationExecutor.execute(() -> {
            try {
                Identity identity = loadOrCreate(context, "");
                flushCloudOutbox(context, identity.credential);
            } catch (Exception error) {
                android.util.Log.w("NexusDeviceIdentity", "Cloud diagnostics sync deferred; queued events retained.", error);
            } finally {
                CLOUD_FLUSH_SCHEDULED.set(false);
            }
        });
    }

    /** Cloud delivery uses its own SQLite ACK flag; local Diagnostics ACKs cannot delete cloud-pending events. */
    private static void flushCloudOutbox(Context context, String credential) {
        synchronized (CLOUD_FLUSH_LOCK) {
            HttpURLConnection connection = null;
            try {
                SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                if (!hasCurrentConsent(prefs) || !prefs.getBoolean(REGISTERED, false)) return;
                if (credential == null || credential.length() != 64) return;
                RdsEventStore store = eventStore(context.getApplicationContext());
                store.migrateLegacyQueues(prefs);
                while (store.pendingCount(RdsEventStore.CHANNEL_CLOUD) > 0) {
                    JSONArray storedBatch = store.readPending(
                            RdsEventStore.CHANNEL_CLOUD, MAX_BATCH, MAX_CLOUD_PAYLOAD_BYTES);
                    if (storedBatch.length() == 0) return;
                    JSONArray batch = new JSONArray();
                    for (int i = 0; i < storedBatch.length(); i++) {
                        batch.put(toCloudEvent(storedBatch.getJSONObject(i)));
                    }
                    JSONObject body = new JSONObject().put("events", batch);
                    if (body.toString().getBytes(StandardCharsets.UTF_8).length > MAX_CLOUD_PAYLOAD_BYTES) {
                        android.util.Log.w("NexusDeviceIdentity", "Cloud batch exceeds upload limit; event remains durably queued.");
                        return;
                    }
                    URL endpoint = new URL(SUPABASE_URL + "/functions/v1/ingest-events");
                    connection = (HttpURLConnection) endpoint.openConnection();
                    connection.setRequestMethod("POST");
                    connection.setConnectTimeout(10000);
                    connection.setReadTimeout(15000);
                    connection.setRequestProperty("apikey", SUPABASE_KEY);
                    connection.setRequestProperty("Authorization", "Bearer " + credential);
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setDoOutput(true);
                    try (OutputStream output = connection.getOutputStream()) {
                        output.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    int status = connection.getResponseCode();
                    InputStream stream = status >= 200 && status < 300
                            ? connection.getInputStream() : connection.getErrorStream();
                    StringBuilder responseText = new StringBuilder();
                    if (stream != null) {
                        try (BufferedReader reader = new BufferedReader(
                                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = reader.readLine()) != null) responseText.append(line);
                        }
                    }
                    if (status < 200 || status >= 300) {
                        android.util.Log.w("NexusDeviceIdentity", "Cloud diagnostics sync deferred: HTTP " + status);
                        return;
                    }
                    JSONObject response = new JSONObject(responseText.toString());
                    if (!response.optBoolean("ok", false)) return;
                    JSONArray ack = response.optJSONArray("acknowledgedEventIds");
                    Set<String> submittedIds = new HashSet<>();
                    for (int i = 0; i < storedBatch.length(); i++) {
                        submittedIds.add(storedBatch.getJSONObject(i).optString("eventId"));
                    }
                    Set<String> acknowledgedIds = new HashSet<>();
                    if (ack != null) for (int i = 0; i < ack.length(); i++) {
                        acknowledgedIds.add(ack.optString(i));
                    }
                    acknowledgedIds.retainAll(submittedIds);
                    if (acknowledgedIds.isEmpty()) return;
                    if (store.acknowledge(RdsEventStore.CHANNEL_CLOUD, acknowledgedIds) == 0) return;
                    if (connection != null) {
                        connection.disconnect();
                        connection = null;
                    }
                }
            } catch (Exception error) {
                android.util.Log.w("NexusDeviceIdentity", "Cloud sync failed; unacknowledged SQLite events remain queued.", error);
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
    }

    private static JSONObject toCloudEvent(JSONObject stored) throws Exception {
        long timestamp = stored.optLong("timestampEpochMs", System.currentTimeMillis());
        java.text.SimpleDateFormat formatter = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US);
        formatter.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        JSONObject event = new JSONObject();
        event.put("eventId", stored.optString("eventId"));
        event.put("sessionId", stored.optString("sessionId", "UNASSIGNED_SESSION"));
        event.put("sequence", stored.optLong("sequence", 0));
        event.put("schemaVersion", stored.optInt("schemaVersion", 1));
        event.put("source", stored.optString("source", "RUNTIME"));
        event.put("severity", stored.optString("severity", "INFO"));
        event.put("title", stored.optString("title", "RDS event"));
        event.put("details", stored.optString("details", ""));
        event.put("timestamp", formatter.format(new java.util.Date(timestamp)));
        return event;
    }

    private boolean isUuid(String value) {
        return value != null && value.matches("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    }

    private Identity loadOrCreate(Context context, String legacyId) throws Exception {
        SharedPreferences prefs = preferences();
        if (prefs.contains(PENDING_RECOVERY_ID)) {
            throw new IllegalStateException("A pending existing-device recovery must be resumed before creating a new installation identity.");
        }
        String installationId = prefs.getString(ID, null);
        String iv = prefs.getString(SECRET_IV, null);
        String encrypted = prefs.getString(SECRET_CIPHER, null);
        boolean hasAnyIdentityState = installationId != null || iv != null || encrypted != null;

        if (hasAnyIdentityState) {
            if (installationId == null || iv == null || encrypted == null) {
                throw new IllegalStateException("Partial installation identity state detected.");
            }
            String credential = decryptCredential(prefs);
            if (credential == null || credential.length() != 64) {
                throw new IllegalStateException("Stored installation credential is invalid.");
            }
            return new Identity(installationId, credential, getOrCreateUniqueCode(prefs));
        }

        String migratedId = parseLegacyUuid(legacyId);
        installationId = migratedId != null ? migratedId : UUID.randomUUID().toString();
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        String credential = toHex(secret);
        encryptCredential(prefs, credential);
        boolean saved = prefs.edit().putString(ID, installationId).putBoolean("registered", false).commit();
        if (!saved) throw new IllegalStateException("Unable to persist installation identity.");
        return new Identity(installationId, credential, getOrCreateUniqueCode(prefs));
    }

    private String getOrCreateUniqueCode(SharedPreferences prefs) throws Exception {
        String iv = prefs.getString(UNIQUE_CODE_IV, null);
        String encrypted = prefs.getString(UNIQUE_CODE_CIPHER, null);
        if (iv != null || encrypted != null) {
            if (iv == null || encrypted == null) throw new IllegalStateException("Partial installation Unique Code state detected.");
            String value = decryptStoredValue(iv, encrypted);
            if (value == null || !value.matches("(?i)^N3D-[0-9A-F]{32}$")) throw new IllegalStateException("Stored installation Unique Code is invalid.");
            return value;
        }
        byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        String value = "N3D-" + toHex(random).toUpperCase(java.util.Locale.ROOT);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] encryptedBytes = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
        boolean saved = prefs.edit()
                .putString(UNIQUE_CODE_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString(UNIQUE_CODE_CIPHER, Base64.encodeToString(encryptedBytes, Base64.NO_WRAP))
                .commit();
        if (!saved) throw new IllegalStateException("Unable to persist installation Unique Code.");
        return value;
    }

    private String decryptStoredValue(String iv, String encrypted) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
        return new String(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    private String parseLegacyUuid(String value) {
        if (value == null || !value.matches("(?i)^N3D-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")) return null;
        return value.substring(4).toLowerCase(java.util.Locale.ROOT);
    }

    private SharedPreferences preferences() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(KEY_ALIAS)) {
            SecretKey existing = (SecretKey) store.getKey(KEY_ALIAS, null);
            if (existing == null) throw new IllegalStateException("Android Keystore identity key is unavailable.");
            return existing;
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build());
        return generator.generateKey();
    }

    private void encryptCredential(SharedPreferences prefs, String credential) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] encrypted = cipher.doFinal(credential.getBytes(StandardCharsets.UTF_8));
        boolean saved = prefs.edit()
                .putString(SECRET_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString(SECRET_CIPHER, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .commit();
        if (!saved) throw new IllegalStateException("Unable to persist encrypted installation credential.");
    }

    private String decryptCredential(SharedPreferences prefs) throws Exception {
        String iv = prefs.getString(SECRET_IV, null);
        String encrypted = prefs.getString(SECRET_CIPHER, null);
        if (iv == null || encrypted == null) return null;
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(),
                new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
        return new String(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        return out.toString();
    }

    private static RdsEventStore eventStore(Context context) {
        RdsEventStore store = RDS_EVENT_STORE;
        if (store == null) {
            synchronized (NexusDeviceIdentityPlugin.class) {
                store = RDS_EVENT_STORE;
                if (store == null) {
                    store = new RdsEventStore(context.getApplicationContext());
                    RDS_EVENT_STORE = store;
                }
            }
        }
        return store;
    }

    /** Private app-local SQLite spool with independent IPC and cloud delivery states. */
    private static final class RdsEventStore extends SQLiteOpenHelper {
        static final int CHANNEL_IPC = 1;
        static final int CHANNEL_CLOUD = 2;
        private static final String DB_NAME = "nexus3d_rds_outbox_v1.db";
        private static final int DB_VERSION = 1;
        private static final String TABLE = "rds_events";
        private static final Object MIGRATION_LOCK = new Object();

        RdsEventStore(Context context) {
            super(context, DB_NAME, null, DB_VERSION);
            setWriteAheadLoggingEnabled(true);
        }

        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE " + TABLE + " ("
                    + "event_id TEXT PRIMARY KEY NOT NULL,"
                    + "payload TEXT NOT NULL,"
                    + "ipc_pending INTEGER NOT NULL DEFAULT 0,"
                    + "cloud_pending INTEGER NOT NULL DEFAULT 0,"
                    + "ipc_retry_count INTEGER NOT NULL DEFAULT 0,"
                    + "created_at INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX rds_events_ipc_pending_idx ON " + TABLE
                    + "(ipc_pending, ipc_retry_count, created_at)");
            db.execSQL("CREATE INDEX rds_events_cloud_pending_idx ON " + TABLE
                    + "(cloud_pending, created_at)");
        }

        @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            // Future migrations must preserve pending rows; never drop the outbox table.
        }

        void migrateLegacyQueues(SharedPreferences prefs) throws Exception {
            synchronized (MIGRATION_LOCK) {
                if (!prefs.getBoolean(SQLITE_MIGRATED, false)) {
                    SQLiteDatabase db = getWritableDatabase();
                    db.beginTransaction();
                    try {
                        importLegacyArray(db, prefs.getString(OUTBOX, "[]"), true, false);
                        importLegacyArray(db, prefs.getString(CLOUD_OUTBOX, "[]"), false, true);
                        importLegacyArray(db, prefs.getString(CLOUD_OVERFLOW_OUTBOX, "[]"), false, true);
                        db.setTransactionSuccessful();
                    } finally {
                        db.endTransaction();
                    }
                    if (!prefs.edit().putBoolean(SQLITE_MIGRATED, true).commit()) {
                        throw new IllegalStateException("SQLite migration marker could not be saved; legacy queues were retained.");
                    }
                }
                if (prefs.contains(OUTBOX) || prefs.contains(CLOUD_OUTBOX)
                        || prefs.contains(CLOUD_OVERFLOW_OUTBOX)) {
                    if (!prefs.edit().remove(OUTBOX).remove(CLOUD_OUTBOX)
                            .remove(CLOUD_OVERFLOW_OUTBOX).commit()) {
                        throw new IllegalStateException("SQLite migration completed, but legacy queue cleanup is pending.");
                    }
                }
            }
        }

        private void importLegacyArray(SQLiteDatabase db, String json, boolean ipc, boolean cloud)
                throws Exception {
            JSONArray values = new JSONArray(json == null ? "[]" : json);
            for (int i = 0; i < values.length(); i++) {
                JSONObject event = values.getJSONObject(i);
                String eventId = event.optString("eventId", "");
                if (!eventId.matches("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")) {
                    throw new IllegalStateException("Legacy RDS outbox contains an invalid event ID; original queue was retained.");
                }
                Cursor cursor = db.query(TABLE, new String[] {"event_id"}, "event_id=?",
                        new String[] {eventId}, null, null, null, "1");
                boolean exists;
                try { exists = cursor.moveToFirst(); } finally { cursor.close(); }
                if (exists) {
                    db.execSQL("UPDATE " + TABLE + " SET "
                            + "ipc_pending=CASE WHEN ipc_pending=1 OR ?=1 THEN 1 ELSE 0 END,"
                            + "cloud_pending=CASE WHEN cloud_pending=1 OR ?=1 THEN 1 ELSE 0 END "
                            + "WHERE event_id=?", new Object[] {ipc ? 1 : 0, cloud ? 1 : 0, eventId});
                } else {
                    ContentValues row = new ContentValues();
                    row.put("event_id", eventId);
                    row.put("payload", event.toString());
                    row.put("ipc_pending", ipc ? 1 : 0);
                    row.put("cloud_pending", cloud ? 1 : 0);
                    row.put("created_at", event.optLong("timestampEpochMs", System.currentTimeMillis()));
                    db.insertOrThrow(TABLE, null, row);
                }
            }
        }

        synchronized int enqueue(JSONArray events, boolean cloudConsent) throws Exception {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                for (int i = 0; i < events.length(); i++) {
                    JSONObject event = events.getJSONObject(i);
                    String eventId = event.optString("eventId", "");
                    if (!eventId.matches("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")) {
                        throw new IllegalArgumentException("RDS event is missing a valid stable UUID.");
                    }
                    Cursor existing = db.query(TABLE, new String[] {"event_id"}, "event_id=?",
                            new String[] {eventId}, null, null, null, "1");
                    boolean duplicate;
                    try { duplicate = existing.moveToFirst(); } finally { existing.close(); }
                    if (duplicate) continue;

                    int payloadBytes = event.toString().getBytes(StandardCharsets.UTF_8).length;
                    long[] ipcUsage = pendingUsage(db, CHANNEL_IPC);
                    long ipcAdditionalBytes = payloadBytes + (ipcUsage[0] == 0 ? 0 : 1);
                    if (ipcUsage[0] >= MAX_QUEUE || ipcUsage[1] + ipcAdditionalBytes > MAX_OUTBOX_BYTES) {
                        throw new IllegalStateException("Local Diagnostics SQLite outbox is full; the complete batch was not accepted.");
                    }
                    if (cloudConsent) {
                        long[] cloudUsage = pendingUsage(db, CHANNEL_CLOUD);
                        long cloudAdditionalBytes = payloadBytes + (cloudUsage[0] == 0 ? 0 : 1);
                        if (cloudUsage[0] >= MAX_CLOUD_PENDING_EVENTS
                                || cloudUsage[1] + cloudAdditionalBytes > MAX_CLOUD_PENDING_BYTES) {
                            throw new IllegalStateException("Cloud SQLite outbox is full; the complete batch was not accepted. Existing events remain queued.");
                        }
                    }
                    ContentValues row = new ContentValues();
                    row.put("event_id", eventId);
                    row.put("payload", event.toString());
                    row.put("ipc_pending", 1);
                    row.put("cloud_pending", cloudConsent ? 1 : 0);
                    row.put("ipc_retry_count", 0);
                    row.put("created_at", event.optLong("timestampEpochMs", System.currentTimeMillis()));
                    db.insertOrThrow(TABLE, null, row);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            return events.length();
        }

        synchronized void ensureUniqueCode(String uniqueCode) throws Exception {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                java.util.ArrayList<ContentValues> updates = new java.util.ArrayList<>();
                java.util.ArrayList<String> ids = new java.util.ArrayList<>();
                Cursor cursor = db.query(TABLE, new String[] {"event_id", "payload"},
                        null, null, null, null, null);
                try {
                    while (cursor.moveToNext()) {
                        String eventId = cursor.getString(0);
                        JSONObject event = new JSONObject(cursor.getString(1));
                        if (event.optString("uniqueCode", "").isBlank()) {
                            event.put("uniqueCode", uniqueCode);
                            ContentValues values = new ContentValues();
                            values.put("payload", event.toString());
                            ids.add(eventId);
                            updates.add(values);
                        }
                    }
                } finally {
                    cursor.close();
                }
                for (int i = 0; i < ids.size(); i++) {
                    db.update(TABLE, updates.get(i), "event_id=?", new String[] {ids.get(i)});
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }

        private long[] pendingUsage(SQLiteDatabase db, int channel) {
            String column = channel == CHANNEL_IPC ? "ipc_pending" : "cloud_pending";
            Cursor cursor = db.rawQuery("SELECT payload FROM " + TABLE + " WHERE " + column + "=1", null);
            long count = 0;
            long bytes = 2; // Match the [] wrapper used by the legacy JSON-array quota.
            try {
                while (cursor.moveToNext()) {
                    if (count > 0) bytes++; // Comma separator between JSON array entries.
                    bytes += cursor.getString(0).getBytes(StandardCharsets.UTF_8).length;
                    count++;
                }
            } finally {
                cursor.close();
            }
            return new long[] {count, bytes};
        }

        synchronized int pendingCount(int channel) {
            String column = channel == CHANNEL_IPC ? "ipc_pending" : "cloud_pending";
            Cursor cursor = getReadableDatabase().rawQuery(
                    "SELECT COUNT(*) FROM " + TABLE + " WHERE " + column + "=1", null);
            try { return cursor.moveToFirst() ? cursor.getInt(0) : 0; }
            finally { cursor.close(); }
        }

        synchronized JSONArray readPending(int channel, int limit, int maxBytes) throws Exception {
            String column = channel == CHANNEL_IPC ? "ipc_pending" : "cloud_pending";
            String order = channel == CHANNEL_IPC
                    ? "ipc_retry_count ASC, created_at ASC, rowid ASC"
                    : "created_at ASC, rowid ASC";
            Cursor cursor = getReadableDatabase().query(TABLE, new String[] {"payload"},
                    column + "=1", null, null, null, order, Integer.toString(limit));
            JSONArray result = new JSONArray();
            int bytes = 2;
            try {
                while (cursor.moveToNext()) {
                    String payload = cursor.getString(0);
                    int size = payload.getBytes(StandardCharsets.UTF_8).length + (result.length() == 0 ? 0 : 1);
                    if (bytes + size > maxBytes) break;
                    result.put(new JSONObject(payload));
                    bytes += size;
                }
            } finally {
                cursor.close();
            }
            return result;
        }

        synchronized int acknowledge(int channel, Set<String> eventIds) {
            if (eventIds == null || eventIds.isEmpty()) return 0;
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            int changed = 0;
            try {
                String column = channel == CHANNEL_IPC ? "ipc_pending" : "cloud_pending";
                ContentValues values = new ContentValues();
                values.put(column, 0);
                for (String id : eventIds) {
                    changed += db.update(TABLE, values, "event_id=? AND " + column + "=1",
                            new String[] {id});
                }
                db.delete(TABLE, "ipc_pending=0 AND cloud_pending=0", null);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            return changed;
        }

        synchronized void incrementIpcRetry(String eventId) {
            getWritableDatabase().execSQL("UPDATE " + TABLE
                    + " SET ipc_retry_count=ipc_retry_count+1 WHERE event_id=? AND ipc_pending=1",
                    new Object[] {eventId});
        }
    }

    private static final class Identity {
        final String installationId;
        final String credential;
        final String uniqueCode;
        Identity(String id, String secret, String code) { installationId = id; credential = secret; uniqueCode = code; }
    }
}
