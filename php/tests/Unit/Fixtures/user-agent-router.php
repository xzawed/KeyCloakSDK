<?php

declare(strict_types=1);

// `UserAgentTest` 의 가짜 Keycloak(`php -S` 라우터) — 받은 경로의 끝 조각과 User-Agent 를 `UA_LOG` 에 한 줄씩 적는다.
$uri = $_SERVER['REQUEST_URI'] ?? '/';
$agent = $_SERVER['HTTP_USER_AGENT'] ?? '<none>';
$lane = basename((string) parse_url(is_string($uri) ? $uri : '/', PHP_URL_PATH));
file_put_contents((string) getenv('UA_LOG'), $lane . ' ' . (is_string($agent) ? $agent : '?') . "\n", FILE_APPEND | LOCK_EX);
if ($lane === 'logout') {
    http_response_code(204);

    return;
}
header('Content-Type: application/json');
echo match ($lane) {
    // fschmtt 은 그랜트의 토큰을 JWT 로 읽는다(`{"alg":"RS256"}` · `{"exp":9999999999}`)
    'token' => '{"access_token":"eyJhbGciOiJSUzI1NiJ9.eyJleHAiOjk5OTk5OTk5OTl9.c2ln","token_type":"Bearer","expires_in":300}',
    'introspect' => '{"active":false}',
    'certs' => '{"keys":[]}',
    'serverinfo' => '{"systemInfo":{"version":"26.6.4"}}',
    default => '{"id":"u1","username":"alice"}',
};
