'use strict'

const http = require('node:http')
const fs = require('node:fs')
const path = require('node:path')

const [root, token, bind, origin] = process.argv.slice(2)
const types = {
  '.m3u8': 'application/vnd.apple.mpegurl',
  '.mpd': 'application/dash+xml',
  '.ts': 'video/mp2t',
  '.mp4': 'video/mp4',
  '.m4s': 'video/iso.segment',
  '.webm': 'video/webm',
  '.mkv': 'video/x-matroska',
  '.mov': 'video/quicktime',
  '.avi': 'video/x-msvideo',
  '.m4a': 'audio/mp4',
  '.aac': 'audio/aac',
  '.mp3': 'audio/mpeg',
  '.wav': 'audio/wav',
  '.flac': 'audio/flac',
  '.ogg': 'audio/ogg',
  '.ac3': 'audio/ac3',
  '.eac3': 'audio/eac3',
  '.vtt': 'text/vtt; charset=utf-8',
  '.jpg': 'image/jpeg',
  '.srt': 'application/x-subrip',
  '.ass': 'text/plain; charset=utf-8',
}
const noFollow = fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK

function byteRange(header, length) {
  if (header === undefined) return [0, length - 1]
  const match = /^bytes=(\d{0,16})-(\d{0,16})$/.exec(header)
  if (!match || (!match[1] && !match[2])) return null
  const endValue = match[2] ? Number(match[2]) : length - 1
  const start = match[1] ? Number(match[1]) : Math.max(0, length - endValue)
  const end = match[1] ? Math.min(endValue, length - 1) : length - 1
  return Number.isSafeInteger(start) && Number.isSafeInteger(end) && start <= end && end < length ? [start, end] : null
}

async function serve(request, response) {
  const headers = { 'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'no-store' }
  if (origin && request.headers.origin === origin) {
    headers['Access-Control-Allow-Origin'] = origin
    headers['Access-Control-Expose-Headers'] = 'Accept-Ranges, Content-Range, Content-Length'
    headers.Vary = 'Origin'
  }
  function finish(code, extra) {
    response.writeHead(code, { ...headers, ...extra })
    response.end()
  }
  const requestPath = request.url?.split('?')[0]
  const prefix = '/' + token + '/'
  if (!requestPath?.startsWith(prefix)) return finish(404)
  if (request.method === 'OPTIONS' && headers['Access-Control-Allow-Origin']) {
    return finish(204, {
      'Access-Control-Allow-Methods': 'GET, HEAD, OPTIONS',
      'Access-Control-Allow-Headers': 'Range',
    })
  }
  if (request.method !== 'GET' && request.method !== 'HEAD') return finish(405, { Allow: 'GET, HEAD' })
  let names
  try { names = requestPath.slice(prefix.length).split('/').map(decodeURIComponent) } catch { return finish(400) }
  if (names.length > 2 || names.some(name =>
    !name || name.startsWith('.') || Buffer.byteLength(name) > 255 || /[/\\:\u0000-\u001f]/.test(name)
  )) return finish(404)
  const mime = types[path.extname(names[names.length - 1]).toLowerCase()]
  if (!mime) return finish(404)
  const file = path.join(root, ...names)
  let handle
  try {
    if (await fs.promises.realpath(file) !== file) return finish(404)
    handle = await fs.promises.open(file, noFollow)
    const info = await handle.stat()
    if (!info.isFile() || info.nlink !== 1 || info.size === 0) return finish(404)
    const range = byteRange(request.headers.range, info.size)
    if (!range) return finish(416, { 'Content-Range': 'bytes */' + info.size })
    const [start, end] = range
    const partial = request.headers.range !== undefined
    const fileHeaders = {
      ...headers,
      'Content-Type': mime,
      'Accept-Ranges': 'bytes',
      'Content-Length': end - start + 1,
    }
    if (partial) fileHeaders['Content-Range'] = 'bytes ' + start + '-' + end + '/' + info.size
    response.writeHead(partial ? 206 : 200, fileHeaders)
    if (request.method === 'HEAD') return response.end()
    const stream = handle.createReadStream({ start, end })
    handle = undefined
    stream.on('error', () => response.destroy())
    response.on('close', () => stream.destroy())
    stream.pipe(response)
  } catch {
    if (response.headersSent) response.destroy()
    else finish(404)
  } finally {
    if (handle) await handle.close().catch(() => {})
  }
}

const server = http.createServer({ maxHeaderSize: 8192, requestTimeout: 10_000, headersTimeout: 5000 }, (req, res) => {
  serve(req, res).catch(() => res.destroy())
})
server.maxConnections = 12
server.setTimeout(15_000, socket => socket.destroy())
server.on('error', () => { process.exitCode = 1 })
server.listen(0, bind, () => process.stdout.write(String(server.address().port) + '\n'))
