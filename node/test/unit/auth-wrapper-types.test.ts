import { expect, it } from 'vitest'
import type { AuthClient } from '../../src/index.js'

// 1.2.0 소비자의 래퍼 — `Parameters<…>` 는 **마지막** 오버로드를 읽는다. `{ signal }` 오버로드가 그 자리에서 `options` 를
// 필수로 두면 옛 인자로 부르던 래퍼가 컴파일되지 않는다(TS2554). 검사는 `npm run typecheck` 가 한다 — 여기 런타임 단언은
// 래퍼가 받은 인자를 그대로 넘기는지만 본다.
it('lets a wrapper typed with Parameters<AuthClient[…]> keep the 1.2.0 arguments', () => {
  const calls: unknown[][] = []
  const record = (...args: unknown[]): Promise<never> => {
    calls.push(args)
    return new Promise(() => undefined)
  }
  const auth = {
    clientCredentialsToken: record,
    exchangeCode: record,
    refresh: record,
    introspect: record,
    logout: record,
  } as unknown as AuthClient
  const clientCredentialsToken = (...a: Parameters<AuthClient['clientCredentialsToken']>) =>
    auth.clientCredentialsToken(...a)
  const exchangeCode = (...a: Parameters<AuthClient['exchangeCode']>) => auth.exchangeCode(...a)
  const refresh = (...a: Parameters<AuthClient['refresh']>) => auth.refresh(...a)
  const introspect = (...a: Parameters<AuthClient['introspect']>) => auth.introspect(...a)
  const logout = (...a: Parameters<AuthClient['logout']>) => auth.logout(...a)

  void clientCredentialsToken()
  void exchangeCode('c', 'https://app.example/cb', 'v')
  void exchangeCode('c', 'https://app.example/cb', 'v', 'n')
  void refresh('r')
  void introspect('t')
  void logout('r')

  expect(calls).toEqual([
    [],
    ['c', 'https://app.example/cb', 'v'],
    ['c', 'https://app.example/cb', 'v', 'n'],
    ['r'],
    ['t'],
    ['r'],
  ])
})
