'use strict'

// This adapter uses the pinned npm distribution's parser and fetcher interfaces.
// npm itself and its bundled dependencies are left byte-for-byte intact.
const [cli, policyFile, mode, ...args] = process.argv.slice(2)
const { readFileSync } = require('node:fs')
const { createRequire } = require('node:module')
const npmRequire = createRequire(cli)
const semver = npmRequire('semver')
const npa = npmRequire('npm-package-arg')
const policy = JSON.parse(readFileSync(policyFile, 'utf8'))

function registrySpec(name, version) {
  const parsed = npa.resolve(name, version || '*')
  if (!['tag', 'range', 'version'].includes(parsed.type)) {
    throw new Error('PACKAGE_SPEC_INVALID')
  }
  return parsed
}

if (mode === 'inspect') {
  try {
    const input = policy.input
    const packages = (input.specs || []).map(({ name, version }) => ({
      type: registrySpec(name, version).type,
    }))
    const { versions = [], installed, latest, engine } = input
    const sorted = versions.filter(v => semver.valid(v)).sort(semver.rcompare)
    const difference = semver.valid(installed) && semver.valid(latest)
      ? (semver.prerelease(latest) ? 'prerelease' : semver.diff(installed, latest)) : null
    const satisfiesEngine = typeof engine === 'string' && semver.validRange(engine)
      ? semver.satisfies(process.version, engine, { includePrerelease: true }) : null
    const range = input.range && semver.validRange(input.range)
    process.stdout.write(JSON.stringify({
      packages, versions: sorted, difference, satisfiesEngine,
      matching: range ? sorted.find(version => semver.satisfies(version, range)) : null,
      sameMajorRanges: (input.constraints || []).map(({ current, range }) => {
        if (!semver.valid(current) || !semver.validRange(range)) return false
        const major = semver.major(current)
        return semver.subset(range, `>=${major}.0.0 <${major + 1}.0.0-0`)
      }),
      comparisons: (input.comparisons || []).map(({ current, target }) =>
        semver.valid(current) && semver.valid(target)
          ? { difference: semver.prerelease(target) ? 'prerelease' : semver.diff(current, target),
              major: semver.major(current) !== semver.major(target) }
          : { difference: null, major: false }),
      wantedSatisfies: Boolean(range && semver.valid(input.wanted) && semver.satisfies(input.wanted, range)),
    }))
  } catch {
    process.stderr.write('PACKAGE_SPEC_INVALID\n')
    process.exitCode = 12
  }
} else {
  const https = require('node:https')
  const http = require('node:http')
  const routes = policy.routes.map(route => ({ ...route, endpoint: new URL(route.url) }))
    .sort((a, b) => b.endpoint.pathname.length - a.endpoint.pathname.length)
  const base = process.cwd()

  function contained(url, route) {
    return url.origin === route.origin && url.pathname.startsWith(route.pathname)
  }

  const request = https.request
  https.request = function (...values) {
    const supplied = typeof values[0] === 'string' || values[0] instanceof URL
    const options = { ...(supplied ? require('node:url').urlToHttpOptions(new URL(values[0])) : {}),
      ...(supplied ? values[1] : values[0]) }
    const callback = values.findLast(value => typeof value === 'function')
    const hostname = options.hostname || options.host
    const host = hostname?.includes(':') && !hostname.startsWith('[') ? `[${hostname}]` : hostname
    const origin = `https://${host}${options.port ? ':' + options.port : ''}`
    const target = new URL(options.path || '/', origin)
    const route = routes.find(entry => contained(target, entry.endpoint))
    if (policy.offline || (options.protocol && options.protocol !== 'https:') ||
        target.origin !== new URL(origin).origin || target.username || target.password || target.search ||
        options.auth || options.socketPath || !route) {
      throw Object.assign(new Error('Registry endpoint is outside this operation’s configured HTTPS routes'), { code: 'ENODEHOSTREGISTRY' })
    }

    const headers = { ...options.headers }
    const relative = decodeURIComponent(target.pathname.slice(route.endpoint.pathname.length))
    const scope = relative.startsWith('@') ? relative.split('/')[0] : ''
    const selected = routes.find(entry => entry.scope === scope) || routes.find(entry => entry.scope === '')
    const safePath = !relative.split('/').some(segment => segment === '..' || segment === '.')
    const credential = safePath && selected?.url === route.url
      ? policy.credentials.find(entry => entry.url === route.url && entry.scope === selected.scope) : null
    for (const header of Object.keys(headers)) {
      if (/^(authorization|proxy-authorization|cookie|host)$/i.test(header)) delete headers[header]
    }
    if (credential?.token) headers.authorization = 'Bearer ' + credential.token
    const req = request.call(this, { ...options, headers, rejectUnauthorized: true })
    req.on('response', response => {
      if (response.statusCode >= 300 && response.statusCode < 400 && response.statusCode !== 304) {
        delete response.headers.location
        response.statusCode = 502
      }
    })
    if (callback) req.on('response', callback)
    return req
  }
  https.get = (...values) => {
    const req = https.request(...values)
    req.end()
    return req
  }
  http.request = http.get = () => {
    throw Object.assign(new Error('Plain HTTP is disabled for npm'), { code: 'ENODEHOSTREGISTRY' })
  }

  function approvedTarball(value) {
    const url = new URL(value)
    return !url.username && !url.password && !url.search && !url.hash &&
      routes.some(route => contained(url, route.endpoint))
  }

  const Fetcher = npmRequire('pacote/lib/fetcher.js')
  const fetch = Fetcher.get
  Fetcher.get = (raw, options) => {
    const spec = npa(raw, options?.where || base)
    if (['git', 'file', 'directory'].includes(spec.type) ||
        (spec.type === 'remote' && !approvedTarball(spec.fetchSpec))) {
      throw Object.assign(new Error('Dependencies must come from an approved npm registry'), { code: 'ENODEHOSTSPEC' })
    }
    return fetch(raw, options)
  }
  process.argv = [process.execPath, cli, ...args]
  require(cli)
}
