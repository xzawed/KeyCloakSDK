/**
 * 정규형 serverUrl(registry config-server-url-issuer-normalisation)의 auth 쪽 — 대문자 스킴 `HTTP://` 설정도 평문
 * http 루프백에 client_credentials 를 끝까지 보낸다. 전에는 저장된 serverUrl 이 `HTTP://…` 그대로라
 * `startsWith('http://')` 가 빗나가 `allowInsecureRequests` 가 걸리지 않았고, openid-client 가 http 요청을 거부했다.
 *
 * ⚠️ 이 파일은 `openid-client` 를 목킹하지 않는다(auth.test.ts 는 목킹한다) — 실제 요청이 나가야 이 성질이 보인다.
 */
import { describe, it, expect } from 'vitest'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { AuthClient } from '../../src/auth.js'
import { defineConfig } from '../../src/config.js'

const REALM = 'r'

function startTokenServer(): Promise<{ server: Server; port: number; paths: string[] }> {
  const paths: string[] = []
  const server = createServer((req, res) => {
    paths.push(`${req.method} ${req.url}`)
    if (req.method === 'POST' && req.url === `/realms/${REALM}/protocol/openid-connect/token`) {
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ access_token: 'at-1', token_type: 'Bearer', expires_in: 300 }))
      return
    }
    res.writeHead(404)
    res.end()
  })
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      resolve({ server, port: (server.address() as AddressInfo).port, paths })
    })
  })
}

describe('config server url canonical — auth', () => {
  it('config server url canonical: HTTP://127.0.0.1:<port> completes client_credentials over plain http', async () => {
    const { server, port, paths } = await startTokenServer()
    try {
      const auth = new AuthClient(
        defineConfig({
          serverUrl: `HTTP://127.0.0.1:${port}`,
          realm: REALM,
          clientId: 'app',
          clientSecret: 'sekret',
        }),
      )
      const tokens = await auth.clientCredentialsToken()
      expect(tokens.accessToken).toBe('at-1')
      expect(paths).toEqual([`POST /realms/${REALM}/protocol/openid-connect/token`])
    } finally {
      await new Promise<void>((resolve) => server.close(() => resolve()))
    }
  })
})
