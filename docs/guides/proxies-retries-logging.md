# Proxies, retries and request logging
<!-- doc-budget: max-bytes=1645 -->

None of the nine SDKs has a setting for these three. This page says what to use instead.

## Outbound proxy

Token, JWKS and admin requests follow the proxy setting the runtime already has:

| Language | What to set |
|---|---|
| Python · Go · C# / .NET · PHP · Rust · Ruby | `HTTPS_PROXY` (`HTTP_PROXY` for an `http://` server) and `NO_PROXY` environment variables |
| Node.js | the same variables **and** Node's own switch: `NODE_USE_ENV_PROXY=1` or `--use-env-proxy`. `1.2.0` and older ignore a proxy |
| Java · Kotlin | JVM system properties: `https.proxyHost`, `https.proxyPort` and `http.nonProxyHosts`. The environment variables are not read |

- An `https://` server is reached through a `CONNECT` tunnel: the proxy sees the host name, not the tokens or the client secret. With an `http://` server it sees both.
- An HTTP client you inject yourself (C# / .NET, PHP, Rust) follows its own proxy settings.

## Retries

No SDK has a retry setting. A network error or a 5xx answer is reported to the caller, who alone knows the deadline and whether sending the request twice is safe. Wrap the call, and repeat a write only when doing it twice is harmless.

Two things can still send a request again: an underlying library, once, when a connection cannot be opened or was closed by the server while idle; and Python's admin client, once, with a new token after a 401.

## Request logging

There is no request hook: it would hand every `Authorization` header and client secret to logging code. Log around your own calls — the SDK's token and configuration types mask their secrets when printed.
