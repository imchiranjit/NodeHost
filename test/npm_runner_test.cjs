'use strict'

const assert = require('node:assert/strict')
const { mkdtempSync, rmSync, symlinkSync, writeFileSync } = require('node:fs')
const { tmpdir } = require('node:os')
const { join, resolve } = require('node:path')
const { spawnSync } = require('node:child_process')
const { test } = require('node:test')

const assets = resolve(__dirname, '../android/app/src/main/assets')
const runner = join(assets, 'package-manager/npm-runner.cjs')
const npm = join(assets, 'runtime/npm')

function temporary(run) {
  const directory = mkdtempSync(join(tmpdir(), 'nodehost-npm-test-'))
  try {
    return run(directory)
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
}

test('bundled npm semver sorts numerically and identifies engine and major changes', () => {
  temporary(directory => {
    const policy = join(directory, 'policy.json')
    writeFileSync(policy, JSON.stringify({ input: {
      specs: [{ name: '@types/node', version: '^24.0.0' }],
      versions: ['2.1.0', '10.2.0', '2.10.0', '2.11.0-rc.1'],
      range: '^2.0.0', engine: '<1',
      comparisons: [{ current: '2.1.0', target: '10.2.0' }, { current: '2.1.0', target: '2.11.0-rc.1' }],
    } }))
    const run = spawnSync(process.execPath, [runner, join(npm, 'bin/npm-cli.js'), policy, 'inspect'], { encoding: 'utf8' })
    assert.equal(run.status, 0, run.stderr)
    const parsed = JSON.parse(run.stdout)
    assert.deepEqual(parsed.versions, ['10.2.0', '2.11.0-rc.1', '2.10.0', '2.1.0'])
    assert.equal(parsed.matching, '2.10.0')
    assert.equal(parsed.satisfiesEngine, false)
    assert.deepEqual(parsed.comparisons, [{ difference: 'major', major: true }, { difference: 'prerelease', major: false }])
  })
})

test('npm transport sends a scoped token only to the configured origin and rejects redirects', () => {
  temporary(directory => {
    const policy = join(directory, 'policy.json')
    const shim = join(directory, 'transport.cjs')
    const cli = join(directory, 'cli.cjs')
    symlinkSync(join(npm, 'node_modules'), join(directory, 'node_modules'), 'dir')
    writeFileSync(policy, JSON.stringify({
      routes: [
        { scope: '', url: 'https://registry.npmjs.org/' },
        { scope: '@private', url: 'https://private.test/npm/' },
      ],
      credentials: [{ scope: '@private', url: 'https://private.test/npm/', token: 'synthetic-private-test' }],
    }))
    writeFileSync(shim, `
      const { EventEmitter } = require('node:events')
      require('node:https').request = options => {
        global.requests ||= []
        global.requests.push(options)
        const request = new EventEmitter()
        request.end = () => request.emit('response',
          { statusCode: 302, headers: { location: 'https://unrelated.test/' } })
        return request
      }
    `)
    writeFileSync(cli, `
      const assert = require('node:assert/strict')
      const https = require('node:https')
      function request(url) {
        https.get(url, { headers: { Authorization: 'Bearer injected', Cookie: 'secret', Host: 'elsewhere.test' } }, response => {
          assert.equal(response.statusCode, 502)
          assert.equal(response.headers.location, undefined)
        })
      }
      request('https://private.test/npm/@private%2Fwidget')
      request('https://private.test/npm/another-package')
      request('https://registry.npmjs.org/chalk')
      assert.throws(() => request('https://other.private.test/npm/@private%2Fwidget'), { code: 'ENODEHOSTREGISTRY' })
      assert.throws(() => require('node:http').get('http://private.test'), { code: 'ENODEHOSTREGISTRY' })
      assert.equal(global.requests[0].headers.authorization, 'Bearer synthetic-private-test')
      assert.equal(global.requests[0].rejectUnauthorized, true)
      assert.deepEqual(global.requests[1].headers, {})
      assert.deepEqual(global.requests[2].headers, {})
    `)
    const run = spawnSync(process.execPath, ['--require', shim, runner, cli, policy, 'npm'], { encoding: 'utf8' })
    assert.equal(run.status, 0, run.stderr)
  })
})
