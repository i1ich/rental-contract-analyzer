// The oracle for spec/vectors/*.jsonl. Each rule is written straight from its statement in
// ../invariants.md, not copied from an implementation: that is what makes a disagreement mean
// something. No dependencies.
//
//   node spec/oracle/vectors.mjs           writes the vectors
//   node spec/oracle/vectors.mjs --check   fails if the files in the repository are out of date

import { readFileSync, writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

const DAY = 24 * 60 * 60 * 1000
const iso = (ms) => new Date(ms).toISOString().replace('.000Z', 'Z')

/** LIC-9: 00:00 UTC on the first 15th strictly after the creation date. Walks the calendar. */
function nextExpiry(createdAt) {
  let day = Math.floor(Date.parse(createdAt) / DAY) * DAY
  do day += DAY
  while (new Date(day).getUTCDate() !== 15)
  return iso(day)
}

/** LIC-8, LIC-5: the one state a key is in, and whether a finished job may be charged to it. */
function licenseState({ status, remainingUses, expiresAt, now }) {
  // No status means active (keys predate the field). An unrecognized one is refused.
  const revoked = !['active', 'exhausted', null].includes(status)
  const expired = expiresAt !== null && Date.parse(now) >= Date.parse(expiresAt)
  const exhausted = status === 'exhausted' || remainingUses <= 0
  return {
    state: revoked ? 'revoked' : expired ? 'expired' : exhausted ? 'exhausted' : 'active',
    // LIC-7: expiry does not stop a job that was already accepted.
    chargeable: !revoked && !exhausted,
  }
}

const expiryCases = [
  ['mid-month', '2026-11-10T09:30:00Z', '2026-11-18T09:30:00Z'],
  ['month-start', '2026-11-01T00:00:00Z'],
  ['boundary', '2026-11-14T23:59:59Z', '2026-11-15T00:00:00Z', '2026-11-15T23:59:59Z', '2026-11-16T00:00:00Z'],
  ['month-end', '2026-01-31T12:00:00Z', '2026-11-30T23:59:59Z'],
  ['year-rollover', '2026-12-14T23:59:59Z', '2026-12-15T00:00:00Z', '2026-12-31T23:59:59Z'],
  ['leap-february', '2028-02-15T00:00:00Z', '2028-02-29T12:00:00Z'],
].flatMap(([tag, ...dates]) =>
  dates.map((createdAt) => ({ in: { createdAt }, op: 'license_expiry', out: nextExpiry(createdAt), tags: [tag] })),
)

const EXPIRY = '2026-12-15T00:00:00Z'
const stateCases = []
for (const status of [null, 'active', 'exhausted', 'revoked', 'ACTIVE', 'typo'])
  for (const remainingUses of [0, 1, 300])
    for (const [when, expiresAt, now] of [
      ['no-expiry', null, '2099-01-01T00:00:00Z'],
      ['before-expiry', EXPIRY, '2026-12-14T23:59:59Z'],
      ['at-expiry', EXPIRY, EXPIRY],
    ]) {
      const input = { expiresAt, now, remainingUses, status }
      stateCases.push({
        in: input,
        op: 'license_state',
        out: licenseState(input),
        tags: [when, status === null ? 'no-status' : `status-${status}`],
      })
    }

let stale = false
for (const [name, cases] of [['license_expiry', expiryCases], ['license_state', stateCases]]) {
  const file = fileURLToPath(new URL(`../vectors/${name}.jsonl`, import.meta.url))
  const text = cases.map((c) => JSON.stringify(c)).join('\n') + '\n'
  if (process.argv.includes('--check')) {
    let current = ''
    try {
      current = readFileSync(file, 'utf8').replace(/\r\n/g, '\n')
    } catch {
      // Missing counts as out of date.
    }
    if (current !== text) {
      stale = true
      console.error(`${name}.jsonl is out of date: run node spec/oracle/vectors.mjs`)
    }
  } else {
    writeFileSync(file, text)
    console.log(`${name}.jsonl: ${cases.length} vectors`)
  }
}
process.exitCode = stale ? 1 : 0
