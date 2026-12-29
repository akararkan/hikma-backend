// Runs only when libphonenumber-js is installed (ask before adding it). Proves the real parser gives the numbers the rules expect for Iraqi formats.
// It uses require(): in an ES-module project replace it with createRequire(import.meta.url). If the library cannot be loaded the tests are skipped, not failed.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { prepareUpload, type NumberParser } from './contacts.js';

// eslint-disable-next-line @typescript-eslint/no-require-imports
let lib: { parsePhoneNumberFromString: (s: string, c: string) => { number: string; isValid(): boolean; getType(): string | undefined } | undefined } | null = null;
try { lib = require('libphonenumber-js/max'); } catch { lib = null; }

/** The adapter the app uses: valid numbers only, mobile or "fixed line or mobile", everything else is not a mobile. */
export const realParser: NumberParser = (raw, region) => {
  const p = lib!.parsePhoneNumberFromString(raw, region);
  if (!p || !p.isValid()) return null;
  const t = p.getType();
  return { e164: p.number, mobile: t === 'MOBILE' || t === 'FIXED_LINE_OR_MOBILE' };
};

test('libphonenumber: Iraqi formats become one E.164 number', { skip: lib === null && 'libphonenumber-js is not installed' }, () => {
  for (const s of ['0750 123 4567', '+964 750 123 4567', '00964750 123 4567', '٠٧٥٠١٢٣٤٥٦٧', '0750-123-4567', '+964 (0) 750 123 4567'])
    assert.deepEqual(realParser(s, 'IQ'), { e164: '+9647501234567', mobile: true }, s);
  assert.deepEqual(realParser('07701234567', 'IQ'), { e164: '+9647701234567', mobile: true });
  assert.deepEqual(realParser('+12025550143', 'IQ'), { e164: '+12025550143', mobile: true });     // US numbers are "fixed line or mobile": kept
});
test('libphonenumber: landlines, junk and too-short numbers are dropped', { skip: lib === null && 'libphonenumber-js is not installed' }, () => {
  assert.deepEqual(realParser('01 234 5678', 'IQ'), { e164: '+96412345678', mobile: false });
  assert.equal(realParser('123', 'IQ'), null); assert.equal(realParser('hello', 'IQ'), null); assert.equal(realParser('', 'IQ'), null);
});
test('prepareUpload with the real parser', { skip: lib === null && 'libphonenumber-js is not installed' }, () => {
  const p = prepareUpload([{ numbers: ['0750 123 4567'] }, { numbers: ['+964 750 123 4567', '01 234 5678'] }, { numbers: ['٠٧٧٠١٢٣٤٥٦٧'] }, { numbers: ['0750 000 0000'] }], { region: 'IQ', parse: realParser, ownE164: '+9647701234567' });
  assert.deepEqual(p.numbers, ['+9647500000000', '+9647501234567'].filter(n => p.numbers.includes(n)));
  assert.ok(p.numbers.includes('+9647501234567')); assert.ok(!p.numbers.includes('+9647701234567')); assert.equal(p.stats.landline, 1); assert.equal(p.stats.own, 1);
});
