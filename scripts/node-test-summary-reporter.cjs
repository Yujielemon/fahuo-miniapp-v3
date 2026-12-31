// V5 D (Issue #99, R19): machine-readable node:test reporter.
//
// `node --test` exits 0 when every test is skipped, when a suite file
// registers zero tests, and when a whole describe block is skipped, so the
// exit code alone cannot gate CI. This reporter emits one JSON line per
// test:summary event (one per entry file plus one global summary) and one
// line per skip/todo/fail event, which run-required-node-tests.cjs then
// validates. Only plain fields are copied out of each event so a test
// error object can never break serialization.
module.exports = async function* summaryReporter(source) {
  for await (const event of source) {
    const data = event.data || {}
    if (event.type === 'test:summary') {
      yield JSON.stringify({
        kind: 'summary',
        entryFile: data.entryFile || null,
        success: data.success === true,
        counts: data.counts || null,
      }) + '\n'
    } else if (
      (event.type === 'test:pass' || event.type === 'test:fail') &&
      (data.skip || data.todo)
    ) {
      // A skipped describe block is not counted in summary.skipped, but its
      // pass event still carries skip:true; surface it explicitly.
      yield JSON.stringify({
        kind: 'skip-or-todo',
        name: data.name || null,
        entryFile: data.entryFile || null,
        file: data.file || null,
        skip: data.skip === true,
        todo: data.todo === true,
      }) + '\n'
    } else if (event.type === 'test:fail') {
      yield JSON.stringify({
        kind: 'fail',
        name: data.name || null,
        entryFile: data.entryFile || null,
        file: data.file || null,
      }) + '\n'
    }
  }
}
