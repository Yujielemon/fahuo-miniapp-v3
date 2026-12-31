// V5 D (Issue #99, R19): run required node:test suites and validate the
// machine-readable results, because `node --test` alone exits 0 for an
// all-skipped suite, a zero-test suite file, a skipped describe block and
// todo tests. A required suite that is missing, executes zero tests, or
// contains any skipped/todo/cancelled/failed test fails this runner; a
// missing or inconsistent result file also fails (never a false green).
// When node --test itself fails, its exit code is preserved unchanged.
//
// Usage:
//   node scripts/run-required-node-tests.cjs [--label <name>] -- <suite...>
// Callers pass the known required suites explicitly plus every discovered
// suite; duplicates are de-duplicated, so a deleted known suite is still
// reported missing even though discovery no longer finds it.
const { spawnSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

function parseArgs(argv) {
  let label = 'node'
  const suites = []
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--label') {
      label = argv[++i] || label
    } else if (argv[i] === '--') {
      suites.push(...argv.slice(i + 1))
      break
    } else {
      suites.push(argv[i])
    }
  }
  return { label, suites }
}

function canonical(file) {
  try {
    return fs.realpathSync(file)
  } catch {
    return path.resolve(file)
  }
}

function checkCounts(problems, where, counts) {
  if (!counts || typeof counts !== 'object') {
    problems.push(`${where}: missing test counts in machine-readable result`)
    return
  }
  for (const key of ['tests', 'passed', 'failed', 'cancelled', 'skipped', 'todo']) {
    if (!Number.isInteger(counts[key]) || counts[key] < 0) {
      problems.push(`${where}: count "${key}" is not a non-negative integer (${counts[key]})`)
      return
    }
  }
  if (counts.tests === 0) {
    problems.push(`${where}: zero tests executed`)
  }
  if (counts.failed > 0) problems.push(`${where}: ${counts.failed} failed test(s)`)
  if (counts.cancelled > 0) problems.push(`${where}: ${counts.cancelled} cancelled test(s)`)
  if (counts.skipped > 0) problems.push(`${where}: ${counts.skipped} skipped test(s)`)
  if (counts.todo > 0) problems.push(`${where}: ${counts.todo} todo test(s)`)
  if (counts.tests > 0 && counts.passed !== counts.tests) {
    problems.push(
      `${where}: passed ${counts.passed} of ${counts.tests} tests; ` +
      'every required test must execute and pass')
  }
}

function validate(label, suites, summaryFile, junitFile) {
  const problems = []

  // Custom reporter JSON lines: one summary per entry file + one global.
  let events = []
  let summaryText = null
  try {
    summaryText = fs.readFileSync(summaryFile, 'utf8')
  } catch {
    problems.push(`${label}: machine-readable summary result missing (${summaryFile})`)
  }
  if (summaryText !== null) {
    for (const line of summaryText.split('\n')) {
      if (!line.trim()) continue
      try {
        events.push(JSON.parse(line))
      } catch {
        problems.push(`${label}: unparseable line in summary result: ${line.slice(0, 120)}`)
      }
    }
  }
  const summaries = events.filter(e => e.kind === 'summary')
  const globalSummaries = summaries.filter(e => !e.entryFile)
  if (globalSummaries.length !== 1) {
    problems.push(
      `${label}: expected exactly one global test summary, found ${globalSummaries.length}`)
  }
  const globalCounts = globalSummaries.length === 1 ? globalSummaries[0].counts : null
  if (globalSummaries.length === 1) {
    if (!globalSummaries[0].success) {
      problems.push(`${label}: global test summary reports success=false`)
    }
    checkCounts(problems, `${label} (all suites)`, globalCounts)
  }

  const required = new Map(suites.map(s => [canonical(s), s]))
  const perFile = new Map()
  for (const summary of summaries) {
    if (!summary.entryFile) continue
    const key = canonical(summary.entryFile)
    if (!required.has(key)) {
      problems.push(`${label}: result for suite that was not required: ${summary.entryFile}`)
    }
    if (perFile.has(key)) {
      problems.push(`${label}: duplicate result summary for ${summary.entryFile}`)
    }
    perFile.set(key, summary)
  }
  for (const [key, display] of required) {
    const summary = perFile.get(key)
    if (!summary) {
      // Zero-test files and files that throw while loading produce no
      // per-file summary at all; both must fail, not pass silently.
      problems.push(`${label}: no executed result for required suite ${display} ` +
        '(zero tests, load error, or suite did not run)')
      continue
    }
    if (!summary.success) {
      problems.push(`${label}: suite ${display} reports success=false`)
    }
    checkCounts(problems, `${label} suite ${display}`, summary.counts)
    if (summary.counts && Number.isInteger(summary.counts.tests)) {
      console.log(
        `Suite ${display}: tests=${summary.counts.tests} passed=${summary.counts.passed} ` +
        `failed=${summary.counts.failed} skipped=${summary.counts.skipped} ` +
        `cancelled=${summary.counts.cancelled} todo=${summary.counts.todo}`)
    }
  }
  for (const event of events) {
    if (event.kind === 'skip-or-todo') {
      problems.push(
        `${label}: ${event.todo ? 'todo' : 'skipped'} test/suite "${event.name}" ` +
        `in ${event.entryFile || event.file || 'unknown file'}`)
    } else if (event.kind === 'fail') {
      problems.push(
        `${label}: failed test "${event.name}" in ${event.entryFile || event.file || 'unknown file'}`)
    }
  }

  // Cross-check the built-in JUnit report: its summary counts must agree
  // with the custom reporter and it must contain no skipped/failure/error
  // testcase children (this also catches a skipped describe block).
  let junit = null
  try {
    junit = fs.readFileSync(junitFile, 'utf8')
  } catch {
    problems.push(`${label}: machine-readable JUnit result missing (${junitFile})`)
  }
  if (junit !== null) {
    const junitCounts = {}
    for (const key of ['tests', 'pass', 'fail', 'cancelled', 'skipped', 'todo']) {
      const match = junit.match(new RegExp(`<!-- ${key} (\\d+) -->`))
      if (!match) {
        problems.push(`${label}: JUnit result has no "${key}" count`)
      } else {
        junitCounts[key] = Number(match[1])
      }
    }
    if (globalCounts && Object.keys(junitCounts).length === 6) {
      const pairs = [
        ['tests', globalCounts.tests], ['pass', globalCounts.passed],
        ['fail', globalCounts.failed], ['cancelled', globalCounts.cancelled],
        ['skipped', globalCounts.skipped], ['todo', globalCounts.todo],
      ]
      for (const [key, expected] of pairs) {
        if (junitCounts[key] !== expected) {
          problems.push(
            `${label}: JUnit ${key}=${junitCounts[key]} disagrees with summary ${expected}`)
        }
      }
    }
    for (const tag of ['skipped', 'failure', 'error']) {
      const found = (junit.match(new RegExp(`<${tag}[\\s>]`, 'g')) || []).length
      if (found > 0) {
        problems.push(`${label}: JUnit result contains ${found} <${tag}> testcase(s)`)
      }
    }
  }

  return problems
}

function main() {
  const { label, suites: requested } = parseArgs(process.argv.slice(2))
  const seen = new Set()
  const suites = []
  for (const suite of requested) {
    const key = canonical(suite)
    if (!seen.has(key)) {
      seen.add(key)
      suites.push(suite)
    }
  }
  if (suites.length === 0) {
    console.error(`::error::${label}: no required test suites given`)
    process.exit(2)
  }
  const missing = suites.filter(suite => {
    try {
      return !fs.statSync(suite).isFile()
    } catch {
      return true
    }
  })
  if (missing.length > 0) {
    for (const suite of missing) {
      console.error(`::error::${label}: missing required test suite: ${suite}`)
    }
    process.exit(1)
  }
  const reporter = path.join(__dirname, 'node-test-summary-reporter.cjs')
  if (!fs.existsSync(reporter)) {
    console.error(`::error::${label}: summary reporter missing: ${reporter}`)
    process.exit(1)
  }

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'required-node-tests-'))
  const summaryFile = path.join(tmpDir, 'summary.jsonl')
  const junitFile = path.join(tmpDir, 'junit.xml')
  let exitCode = 1
  let signal = null
  try {
    console.log(`Running ${label} suite(s): ${suites.join(', ')}`)
    const result = spawnSync(process.execPath, [
      '--test',
      '--test-reporter=spec',
      '--test-reporter-destination=stdout',
      `--test-reporter=${reporter}`,
      `--test-reporter-destination=${summaryFile}`,
      '--test-reporter=junit',
      `--test-reporter-destination=${junitFile}`,
      ...suites,
    ], { stdio: 'inherit' })
    if (result.error) {
      console.error(`::error::${label}: could not run node --test: ${result.error.message}`)
    } else {
      const problems = validate(label, suites, summaryFile, junitFile)
      for (const problem of problems) {
        console.error(`::error::${problem}`)
      }
      if (result.signal) {
        console.error(`::error::${label}: node --test terminated by signal ${result.signal}`)
        signal = result.signal
      } else if (result.status !== 0) {
        // Preserve the real node --test failure exit code unchanged.
        console.error(
          `::error::${label}: node --test failed with exit code ${result.status} (preserved)`)
        exitCode = result.status
      } else if (problems.length > 0) {
        console.error(
          `::error::${label}: node --test exited 0 but result validation failed ` +
          `(${problems.length} problem(s) above)`)
        exitCode = 1
      } else {
        console.log(`${label}: all ${suites.length} required suite(s) executed and passed, ` +
          '0 skipped/cancelled/todo/failed.')
        exitCode = 0
      }
    }
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true })
  }
  if (signal) {
    process.kill(process.pid, signal)
  }
  process.exit(exitCode)
}

main()
