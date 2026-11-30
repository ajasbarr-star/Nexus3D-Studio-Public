import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const nativeSource = readFileSync(
  new URL("../../native/android/NexusDeviceIdentityPlugin.java", import.meta.url),
  "utf8"
);

test("local Diagnostics heartbeat sends the complete installation identity", () => {
  const heartbeat = nativeSource.match(
    /private static void sendBridgeHeartbeat\(Context context\) \{([\s\S]*?)\n    \}/
  )?.[1] ?? "";
  assert.ok(heartbeat, "heartbeat implementation must exist");
  assert.match(heartbeat, /extras\.putString\("deviceId",\s*deviceId\)/);
  assert.match(heartbeat, /extras\.putString\("uniqueCode",\s*uniqueCode\)/);
  assert.match(heartbeat, /response\.getBoolean\("authenticated",\s*false\)/);
  assert.match(heartbeat, /deviceId\.equals\(response\.getString\("deviceId"\)\)/);
  assert.match(heartbeat, /"ACTIVE"\.equals\(response\.getString\("connectionStatus"\)\)/);
  assert.match(heartbeat, /response\.getLong\("recordId",\s*0L\)\s*>\s*0L/);
});

test("local report batches authenticate the envelope and validate ACK identity", () => {
  const sender = nativeSource.match(
    /private int flushOutbox\(\) throws Exception \{([\s\S]*?)\n    \}\n\n    private Bundle callDiagnosticsProvider/
  )?.[1] ?? "";
  assert.ok(sender, "outbox sender implementation must exist");
  assert.match(sender, /callDiagnosticsProvider\(batch,\s*authorities,\s*deviceId,\s*uniqueCode\)/);
  assert.match(sender, /response\.getBoolean\("authenticated",\s*false\)/);
  assert.match(sender, /deviceId\.equals\(response\.getString\("deviceId"\)\)/);
  assert.match(sender, /batchIds\.contains\(eventId\)/);
});

test("Diagnostics IPC request envelope carries Device ID and Unique Code", () => {
  const providerCall = nativeSource.match(
    /private Bundle callDiagnosticsProvider\([\s\S]*?\n    \}/
  )?.[0] ?? "";
  assert.ok(providerCall, "provider call implementation must exist");
  assert.match(providerCall, /extras\.putString\("deviceId",\s*deviceId\)/);
  assert.match(providerCall, /extras\.putString\("uniqueCode",\s*uniqueCode\)/);
  assert.match(providerCall, /"ingestBatch"/);
});

test("identity helpers used by the scheduled heartbeat are static-safe", () => {
  assert.match(nativeSource, /private static boolean isUuid\\(String value\\)/);
  assert.match(nativeSource, /private static String getOrCreateUniqueCode\\(SharedPreferences prefs\\)/);
  assert.match(nativeSource, /private static SecretKey getOrCreateKey\\(\\)/);
});
