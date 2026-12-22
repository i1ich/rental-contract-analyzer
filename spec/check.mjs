// Every spec check in one command, locally and in CI:  node spec/check.mjs
// Needs Node 20+, network access the first time (npx downloads Quint) and PowerShell.

import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const ROOT = fileURLToPath(new URL('..', import.meta.url))
const QUINT = 'npx --yes @informalsystems/quint@0.35.0'
const MODEL = 'spec/model/job_license.qnt'
const RUN = `${QUINT} run ${MODEL} --backend=typescript --max-steps=40 --max-samples=5000`
const POWERSHELL = process.platform === 'win32' ? 'powershell -ExecutionPolicy Bypass' : 'pwsh'

// Situations the invariant is about. If random traces stop reaching one, "no violation" is empty.
const WITNESSES = ['someJobDone', 'keyUsedUp', 'workerOutlivesItsJob', 'duplicateAfterOutcome']

let failed = false
function check(name, command, verdict = ({ status }) => (status === 0 ? null : 'command failed')) {
  const { status, stdout, stderr } = spawnSync(command, { cwd: ROOT, shell: true, encoding: 'utf8' })
  const output = `${stdout}${stderr}`
  const problem = verdict({ status, output })
  console.log(`${problem ? 'FAIL' : 'ok  '} ${name}${problem ? `: ${problem}` : ''}`)
  if (problem) {
    failed = true
    console.log(output.trimEnd().split('\n').slice(-40).join('\n'))
  }
}

check('vectors match the oracle', 'node spec/oracle/vectors.mjs --check')
check('PowerShell key expiry matches the vectors', `${POWERSHELL} -NoProfile -File scripts/test-license-expiry.ps1`)
check('model type-checks', `${QUINT} typecheck ${MODEL}`)
check('model scenarios pass', `${QUINT} test --backend=typescript ${MODEL}`)
check('no violation of `safe` in sampled traces', `${RUN} --invariant=safe --witnesses ${WITNESSES.join(' ')}`,
  ({ status, output }) => {
    if (status !== 0) return 'violated, or the run failed'
    const unseen = WITNESSES.filter((w) => !(Number(output.match(new RegExp(`${w} was observed in (\\d+)`))?.[1]) > 0))
    return unseen.length ? `traces never reached ${unseen.join(', ')}` : null
  })
// LIC-6 is a known violation. When this starts to fail, it was fixed: move it into `safe`.
check('LIC-6 is still the known violation', `${RUN} --invariant=spendBounded`,
  ({ output }) => (output.includes('[violation]') ? null : 'no violation found: update invariants.md'))

process.exit(failed ? 1 : 0)
