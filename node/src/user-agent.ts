/**
 * The `User-Agent` of every request the SDK sends. The version is a constant, not a JSON import of `package.json`: that
 * import prints an ExperimentalWarning on Node 22.0-22.12. `user-agent.test.ts` compares it with `package.json`.
 */
export const USER_AGENT = 'keycloak-sdk-node/1.2.0'

/** `init` carrying {@link USER_AGENT} — it replaces the one oauth4webapi or jose put there. `init` is not changed. */
export function identified<T extends RequestInit>(init: T): T & { headers: Headers } {
  const headers = new Headers(init.headers)
  headers.set('user-agent', USER_AGENT)
  return { ...init, headers }
}
