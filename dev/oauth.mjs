// Loopback fixture for the existing Spring OAuth client. No external providers.
import { createServer } from 'node:http'
import { randomUUID } from 'node:crypto'

const callback = 'http://localhost:8080/login/oauth2/code/github'
const secret = process.env.ON_LOCAL_OAUTH_SECRET
if (!secret) throw new Error('Run bash dev/local.sh up first')
const basic = 'Basic ' + Buffer.from('on-local:' + secret).toString('base64')
const codes = new Set()
const tokens = new Set()

function issue(set) {
  const value = randomUUID()
  set.add(value)
  setTimeout(() => set.delete(value), 30_000).unref()
  return value
}

createServer(async (req, res) => {
  res.setHeader('Cache-Control', 'no-store')
  const { pathname, searchParams } = new URL(req.url, 'http://127.0.0.1:18080')
  if (req.method === 'GET' && pathname === '/authorize' &&
      searchParams.get('client_id') === 'on-local' &&
      searchParams.get('redirect_uri') === callback && searchParams.get('state')) {
    const target = new URL(callback)
    target.searchParams.set('state', searchParams.get('state'))
    target.searchParams.set('code', issue(codes))
    return res.writeHead(302, { Location: target.href }).end()
  }
  res.setHeader('Content-Type', 'application/json')
  if (req.method === 'POST' && pathname === '/token' && req.headers.authorization === basic) {
    let body = ''
    for await (const chunk of req) {
      body += chunk
      if (body.length > 4096) return res.writeHead(413).end()
    }
    const form = new URLSearchParams(body)
    if (form.get('redirect_uri') === callback && codes.delete(form.get('code'))) {
      return res.end(JSON.stringify({ access_token: issue(tokens), token_type: 'Bearer', expires_in: 30 }))
    }
  }
  if (req.method === 'GET' && pathname === '/user' &&
      req.headers.authorization?.startsWith('Bearer ') &&
      tokens.delete(req.headers.authorization.slice(7))) {
    return res.end(JSON.stringify({ id: 'on-local-1', login: 'local' }))
  }
  res.writeHead(400).end('{"error":"invalid_request"}')
}).listen(18080, '127.0.0.1', () => console.log('Local OAuth fixture ready on 127.0.0.1:18080'))
