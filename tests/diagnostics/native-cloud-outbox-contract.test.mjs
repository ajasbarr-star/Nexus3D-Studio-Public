import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';

const source = fs.readFileSync(
  new URL('../../native/android/NexusDeviceIdentityPlugin.java', import.meta.url),
  'utf8'
);
const start = source.indexOf('public synchronized void enqueueRdsEvents(PluginCall call)');
const end = source.indexOf('public synchronized void flushRdsOutbox(PluginCall call)', start);
assert.notEqual(start, -1, 'native enqueueRdsEvents implementation must exist');
assert.notEqual(end, -1, 'native flushRdsOutbox implementation must exist');
const enqueue = source.slice(start, end);

test('cloud queue saturation rejects the entire batch before durable commit', () => {
  const rejectAt = enqueue.indexOf('Cloud diagnostics outbox is full; batch was not accepted');
  const commitAt = enqueue.indexOf('outboxUpdate.commit()');
  assert.notEqual(rejectAt, -1, 'full active+overflow queues must fail closed');
  assert.notEqual(commitAt, -1, 'outbox transaction commit must exist');
  assert.ok(rejectAt < commitAt, 'capacity rejection must happen before any queue commit');
  assert.doesNotMatch(enqueue, /cloudQueueFull\s*=\s*true/,
    'a full cloud queue must not be converted into a successful partial acceptance');
});

test('both cloud queues are persisted in the same commit as the IPC queue', () => {
  assert.match(enqueue,
    /putString\(CLOUD_OUTBOX, cloudQueue\.toString\(\)\)\s*\.putString\(CLOUD_OVERFLOW_OUTBOX, cloudOverflow\.toString\(\)\)/,
    'active and overflow cloud queues must be committed together');
  assert.match(enqueue, /putString\(OUTBOX, queue\.toString\(\)\)/,
    'local Diagnostics IPC queue must be committed with the batch');
  assert.match(enqueue, /if \(!outboxUpdate\.commit\(\)\)/,
    'enqueue must reject if durable SharedPreferences commit fails');
});

test('success is reported only after the durable commit succeeds', () => {
  const commitAt = enqueue.indexOf('outboxUpdate.commit()');
  const acceptedAt = enqueue.indexOf('result.put("accepted", incoming.length())');
  assert.ok(commitAt !== -1 && acceptedAt > commitAt,
    'accepted count must be returned only after durable commit');
  assert.match(enqueue, /boolean cloudQueuePersisted = cloudConsent;/,
    'cloud persistence status must reflect whether cloud consent is active');
  assert.match(enqueue, /result\.put\("cloudQueueFull", false\)/,
    'a successful enqueue response guarantees that the cloud queues were not full');
  assert.doesNotMatch(enqueue, /cloudQueueFull\s*\)/,
    'the response must not reference the removed mutable saturation flag');
});

test('cloud capacity checks enforce both event-count and byte quotas', () => {
  const helperStart = source.indexOf('private static boolean canAppendCloudEvent(');
  const helperEnd = source.indexOf('private static void promoteCloudOverflow(', helperStart);
  const helper = source.slice(helperStart, helperEnd);
  assert.match(helper, /queue\.length\(\) >= MAX_QUEUE/,
    'cloud queue must enforce the event-count cap');
  assert.match(helper, /MAX_CLOUD_OUTBOX_BYTES/,
    'cloud queue must enforce the byte cap');
});
