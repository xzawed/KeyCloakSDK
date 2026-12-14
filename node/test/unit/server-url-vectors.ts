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
  ['accept', 'http://keycloak_server:8080'],
  ['accept', 'https://kc.example.com/auth'],
  ['accept', 'http://127.0.0.1:8080'],
  ['accept', 'HTTP://kc.example.com'],
  ['accept', 'https://kc.example.com////'],
  ['accept', 'http://127.0.0.1:65535'],
  ['accept', 'http://[::1]:8080'],
  ['accept', 'http://user@kc.example.com'],
]

export const SERVER_URL_REFUSAL_PREFIX = 'serverUrl must be an absolute http(s) URL: '
