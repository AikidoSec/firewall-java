## New features

- Adds support for Java 26 and 27
- Adds support for serving Sidequest decoys in Spring MVC, Spring WebFlux, and Javalin
- Adds support for excluding routes from request counts by exact match or suffix. Zen still checks those requests
- Adds support for trusting proxies by IP range or hop count with `AIKIDO_TRUST_PROXY`
- Adds support for `Retry-After` on Javalin rate-limit responses. Custom filters can use `retryAfterSeconds()` to set the header
- Adds support for [`Track.track()`](https://github.com/AikidoSec/firewall-java/blob/main/docs/track.md) in Spring WebFlux
- Adds support for Kotlin suspend controllers and request-scoped coroutines in Spring MVC and WebFlux

## Improvements

- Zen now picks the rightmost non-private IP in the forwarded header by default, which can change the IP used for blocking and rate limiting
- Zen logs a startup warning if Spring Boot's forwarded-header settings can affect which IP Zen sees
- Improves compatibility with Spring Boot 4 for WebFlux request tracking and response status reporting
- The [setup guide](https://github.com/AikidoSec/firewall-java#gradle) shows how to declare `agent_api.jar` as compile-only to avoid duplicate Zen classes at runtime

## Bug fixes

- Fixes missed detections in Spring MVC by preserving request context in async handlers, `@Async` methods, and executor tasks
- Fixes missed detections in Spring WebFlux when Reactor switches threads during a request
- Fixes SQL injection false positives for escaped quotes and backslashes, quoted names, JOIN-like text, numeric lists and comparisons, and ORM conditions

Upgrade note: `AIKIDO_TRUST_PROXY=1` now means one trusted hop. If you used `1` to enable the default behavior, switch to `true`. See the [proxy upgrade guide](https://github.com/AikidoSec/firewall-java/blob/main/docs/proxy.md#upgrading-from-boolean-only-proxy-settings)
