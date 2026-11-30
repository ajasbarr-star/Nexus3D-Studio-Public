import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';

const source = fs.readFileSync(
  new URL('../../native/android/NexusDeviceIdentityPlugin.java', import.meta.url),
  'utf8'
);
const storeStart = source.indexOf('private static final class RdsEventStore extends SQLiteOpenHelper');
const storeEnd = source.indexOf('private static final class Identity', storeStart);
assert.notEqual(storeStart, -1, 'native SQLite event store must exist');
assert.notEqual(storeEnd, -1, 'SQLite event store must end before identity model');
const store = source.slice(storeStart, storeEnd);
const enqueueStart = source.indexOf('public synchronized void enqueueRdsEvents(PluginCall call)');
const enqueueEnd = source.indexOf('public synchronized void flushRdsOutbox(PluginCall call)', enqueueStart);
assert.notEqual(enqueueStart, -1, 'native enqueue method must exist');
assert.notEqual(enqueueEnd, -1, 'native flush method must exist');
const enqueue = source.slice(enqueueStart, enqueueEnd);
const ipcStart = source.indexOf('private int flushOutbox() throws Exception');
const ipcEnd = source.indexOf('private Bundle callDiagnosticsProvider(', ipcStart);
const ipcFlush = source.slice(ipcStart, ipcEnd);
const cloudStart = source.indexOf('private static void flushCloudOutbox(Context context, String credential)');
const cloudEnd = source.indexOf('private static JSONObject toCloudEvent(', cloudStart);
const cloudFlush = source.slice(cloudStart, cloudEnd);

test('SQLite stores one event row with independent IPC and cloud delivery states', () => {
  assert.match(store, /event_id TEXT PRIMARY KEY NOT NULL/);
  assert.match(store, /payload TEXT NOT NULL/);
  assert.match(store, /ipc_pending INTEGER NOT NULL DEFAULT 0/);
  assert.match(store, /cloud_pending INTEGER NOT NULL DEFAULT 0/);
  assert.match(store, /ipc_retry_count INTEGER NOT NULL DEFAULT 0/);
  assert.match(store, /rds_events_ipc_pending_idx/);
  assert.match(store, /rds_events_cloud_pending_idx/);
});

test('legacy SharedPreferences queues migrate before their keys are removed', () => {
  const migrationStart = store.indexOf('void migrateLegacyQueues(SharedPreferences prefs)');
  const migrationEnd = store.indexOf('private void importLegacyArray(', migrationStart);
  const migration = store.slice(migrationStart, migrationEnd);
  assert.match(migration, /importLegacyArray\(db, prefs\.getString\(OUTBOX/);
  assert.match(migration, /importLegacyArray\(db, prefs\.getString\(CLOUD_OUTBOX/);
  assert.match(migration, /importLegacyArray\(db, prefs\.getString\(CLOUD_OVERFLOW_OUTBOX/);
  assert.ok(migration.indexOf('db.setTransactionSuccessful()') <
    migration.indexOf('putBoolean(SQLITE_MIGRATED, true)'),
    'SQLite import transaction must commit before migration marker');
  assert.ok(migration.indexOf('putBoolean(SQLITE_MIGRATED, true)') <
    migration.indexOf('remove(OUTBOX)'),
    'legacy preferences may be cleared only after the SQLite migration marker');
  assert.match(store, /Legacy RDS outbox contains an invalid event ID; original queue was retained/);
});

test('new batches are accepted only after quota checks and one SQLite transaction', () => {
  const start = store.indexOf('synchronized int enqueue(JSONArray events, boolean cloudConsent)');
  const end = store.indexOf('synchronized void ensureUniqueCode(', start);
  const method = store.slice(start, end);
  assert.match(method, /db\.beginTransaction\(\)/);
  assert.match(method, /db\.setTransactionSuccessful\(\)/);
  assert.match(method, /db\.endTransaction\(\)/);
  assert.match(method, /MAX_QUEUE/);
  assert.match(method, /MAX_OUTBOX_BYTES/);
  assert.match(method, /MAX_CLOUD_PENDING_EVENTS/);
  assert.match(method, /MAX_CLOUD_PENDING_BYTES/);
  assert.match(source, /MAX_CLOUD_PENDING_EVENTS = MAX_QUEUE \* 2/);
  assert.match(source, /MAX_CLOUD_PENDING_BYTES = MAX_CLOUD_OUTBOX_BYTES \* 2/);
  assert.match(method, /throw new IllegalStateException\("Cloud SQLite outbox is full/);
  assert.match(method, /db\.insertOrThrow\(TABLE/);
  assert.ok(method.indexOf('db.setTransactionSuccessful()') > method.indexOf('db.insertOrThrow(TABLE'),
    'the transaction is marked successful only after all event inserts pass');
});

test('IPC and cloud acknowledgments update only their own delivery flag', () => {
  const start = store.indexOf('synchronized int acknowledge(int channel, Set<String> eventIds)');
  const end = store.indexOf('synchronized void incrementIpcRetry(', start);
  const method = store.slice(start, end);
  assert.match(method, /channel == CHANNEL_IPC \? "ipc_pending" : "cloud_pending"/);
  assert.match(method, /db\.delete\(TABLE, "ipc_pending=0 AND cloud_pending=0"/);
  assert.match(method, /db\.beginTransaction\(\)/);
  assert.match(method, /db\.setTransactionSuccessful\(\)/);
});

test('failed IPC delivery increments retry count without deleting the event', () => {
  assert.match(ipcFlush, /store\.incrementIpcRetry\(headId\)/);
  assert.match(ipcFlush, /store\.acknowledge\(RdsEventStore\.CHANNEL_IPC, acknowledgedIds\)/);
  assert.match(store, /ipc_retry_count ASC, created_at ASC, rowid ASC/);
  assert.match(store, /ipc_retry_count=ipc_retry_count\+1/);
});

test('cloud uploads require consent and only cloud acknowledgments clear cloud-pending state', () => {
  assert.match(cloudFlush, /!hasCurrentConsent\(prefs\)/);
  assert.match(cloudFlush, /acknowledgedEventIds/);
  assert.match(cloudFlush, /store\.acknowledge\(RdsEventStore\.CHANNEL_CLOUD, acknowledgedIds\)/);
  assert.match(enqueue, /store\.enqueue\(prepared, cloudConsent\)/);
});

test('successful enqueue response is returned only after SQLite enqueue returns', () => {
  const storedAt = enqueue.indexOf('store.enqueue(prepared, cloudConsent)');
  const acceptedAt = enqueue.indexOf('result.put("accepted", accepted)');
  const resolveAt = enqueue.indexOf('call.resolve(result)');
  assert.ok(storedAt >= 0 && acceptedAt > storedAt && resolveAt > acceptedAt,
    'the native bridge must report acceptance only after the SQLite store operation returns');
  assert.match(enqueue, /result\.put\("durableStore", "sqlite"\)/);
  assert.match(enqueue, /result\.put\("cloudQueueFull", false\)/);
});

test('acknowledgments are restricted to event IDs in the submitted batch', () => {
  assert.match(ipcFlush, /acknowledgedIds\.retainAll\(submittedIds\)/);
  assert.match(cloudFlush, /acknowledgedIds\.retainAll\(submittedIds\)/);
  const retryStart = source.indexOf('private static void retryLocalOutbox(Context context)');
  const retryEnd = source.indexOf('private void scheduleCloudOutboxFlush()', retryStart);
  const retry = source.slice(retryStart, retryEnd);
  assert.match(retry, /acknowledged\.retainAll\(submitted\)/);
  assert.match(retry, /!prefs\.getBoolean\(LOCAL_OUTBOX_READY, false\)/,
    'periodic retries must wait until startup migration and identity metadata are ready');
});

test('local SQLite delivery retries from the foreground heartbeat and after app startup', () => {
  assert.match(source, /sendBridgeHeartbeat\(context\); retryLocalOutbox\(context\)/);
  const startupStart = source.indexOf('public void getOrCreateIdentity(PluginCall call)');
  const startupEnd = source.indexOf('public synchronized void registerNewInstallation', startupStart);
  const startup = source.slice(startupStart, startupEnd);
  assert.match(startup, /store\.migrateLegacyQueues\(prefs\)/);
  assert.match(startup, /flushOutbox\(\)/);
});

test('RDS flush reports SQLite pending counts instead of legacy preference queue lengths', () => {
  const flushStart = source.indexOf('public synchronized void flushRdsOutbox(PluginCall call)');
  const flushEnd = source.indexOf('private JSONObject toBridgeEvent(', flushStart);
  const method = source.slice(flushStart, flushEnd);
  assert.match(method, /store\.pendingCount\(RdsEventStore\.CHANNEL_IPC\)/);
  assert.match(method, /store\.pendingCount\(RdsEventStore\.CHANNEL_CLOUD\)/);
  assert.match(method, /durableStore", "sqlite"/);
});

test('editor startup schedules local outbox migration and retry', () => {
  const start = source.indexOf('public void getOrCreateIdentity(PluginCall call)');
  const end = source.indexOf('public synchronized void registerNewInstallation', start);
  const startup = source.slice(start, end);
  assert.match(startup, /store\.migrateLegacyQueues\(prefs\)/);
  assert.match(startup, /flushOutbox\(\)/);
});
