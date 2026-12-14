/**
 * 아홉 언어 공유 serverUrl 벡터(config-validation-gaps) — 한 표. `defineConfig` 와 주입 경로 `AdminClient.create` 가
 * 같은 표를 돈다. 거부는 KeycloakConfigError · 메시지 접두 · 입력 미포함, 수락은 생성 성공.
 */
export const CONFIG_SERVER_URL_VECTORS: ReadonlyArray<readonly ['refuse' | 'accept', string]> = [
  ['refuse', 'kc.example.com'],
  ['refuse', 'kc.example:8080'],
  ['refuse', 'http://kc example.com'],
  ['refuse', 'ftp://kc.example.com'],
  ['refuse', 'http:foo'],
  ['refuse', '/relative'],
  ['refuse', 'http://'],
  ['refuse', 'http://[::1'],
  ['refuse', 'http://127.0.0.1:65536'],
  ['refuse', 'http://:8080'],
  ['refuse', ' http://kc.example.com'],
  ['refuse', 'http://kc.example.com '],
  ['refuse', 'http://kc.exa\tmple.com'],
  ['refuse', 'http://kc.example.com/?x=1'],
  ['refuse', 'http://kc.example.com#f'],
  ['refuse', 'http://kc.example.com:0'],
  ['refuse', 'http://kc.example.com:'],
  ['refuse', 'http://[::1]:'],
  ['refuse', 'http://user@kc.example.com'],
  ['refuse', 'http://user:pw@kc.example.com:8080'],
  ['refuse', 'http://@kc.example.com'],
  ['accept', 'http://keycloak_server:8080'],
  ['accept', 'https://kc.example.com/auth'],
  ['accept', 'http://127.0.0.1:8080'],
  ['accept', 'HTTP://kc.example.com'],
  ['accept', 'https://kc.example.com////'],
  ['accept', 'http://127.0.0.1:65535'],
  ['accept', 'http://[::1]:8080'],
]

export const SERVER_URL_REFUSAL_PREFIX = 'serverUrl must be an absolute http(s) URL: '

/**
 * 거부 사유 — 위 표의 거부 중 이 둘은 사유까지 정해져 있다(아홉 언어 공통 정규형 계약). userinfo 는 입력을 싣지 않는 고정
 * 문장이고, 빈 포트(`host:`)는 포트 0 과 같은 거부다.
 */
export const CONFIG_SERVER_URL_REFUSAL_REASONS: ReadonlyArray<readonly [string, string]> = [
  ['http://user@kc.example.com', 'userinfo not allowed'],
  ['http://user:pw@kc.example.com:8080', 'userinfo not allowed'],
  ['http://@kc.example.com', 'userinfo not allowed'],
  ['http://kc.example.com:', 'port out of range'],
  ['http://[::1]:', 'port out of range'],
]

/**
 * 정규형(registry config-server-url-issuer-normalisation) — serverUrl → realm `r` 의 issuer. Keycloak 26.6.4 는 `iss` 에
 * 대문자 스킴 · 기본 포트 · 0 으로 채운 포트를 쓰지 않고 host 의 대소문자는 지킨다. 정규형 serverUrl 은 issuer 에서
 * `/realms/r` 을 뗀 값이다.
 */
export const CONFIG_SERVER_URL_CANONICAL_VECTORS: ReadonlyArray<readonly [string, string]> = [
  ['HTTP://kc.example.com', 'http://kc.example.com/realms/r'],
  ['Https://KC.example.com:443/auth/', 'https://KC.example.com/auth/realms/r'],
  ['http://kc.example.com:80', 'http://kc.example.com/realms/r'],
  ['https://kc.example.com:443', 'https://kc.example.com/realms/r'],
  ['http://kc.example.com:443', 'http://kc.example.com:443/realms/r'],
  ['https://kc.example.com:80', 'https://kc.example.com:80/realms/r'],
  ['http://kc.example.com:080', 'http://kc.example.com/realms/r'],
  ['http://kc.example.com:08080', 'http://kc.example.com:8080/realms/r'],
  ['http://KC.Example.COM:8080', 'http://KC.Example.COM:8080/realms/r'],
  ['http://[::1]:80', 'http://[::1]/realms/r'],
  ['http://[::1]:8080/', 'http://[::1]:8080/realms/r'],
  ['HTTP://kc.example.com:80/auth', 'http://kc.example.com/auth/realms/r'],
  ['http://kc.example.com:8080/Auth', 'http://kc.example.com:8080/Auth/realms/r'],
]

/** 정규형 표에서 그 입력의 정규 serverUrl(= issuer 에서 `/realms/r` 을 뗀 값), 표에 없으면 후행 슬래시만 뗀 입력. */
export function canonicalServerUrlOf(serverUrl: string): string {
  const row = CONFIG_SERVER_URL_CANONICAL_VECTORS.find(([input]) => input === serverUrl)
  return row ? row[1].slice(0, -'/realms/r'.length) : serverUrl.replace(/\/+$/, '')
}
