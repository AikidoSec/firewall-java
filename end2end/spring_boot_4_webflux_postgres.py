from utils import App, Request

spring_boot_4_webflux_postgres_app = App(8112)

spring_boot_4_webflux_postgres_app.add_payload("sql",
    safe_request=Request("/api/pets/create", body={"name": "Bobby"}),
    unsafe_request=Request("/api/pets/create", body={"name": "Malicious Pet', 'Gru from the Minions') -- "})
)
spring_boot_4_webflux_postgres_app.add_payload("command injection",
    safe_request=Request("/api/commands/execute/Johnny", method='GET'),
    unsafe_request=Request("/api/commands/execute/%27%3B%20sleep%202%3B%20%23%20", method='GET'),
)

# Test that spring handles cookies correctly:
spring_boot_4_webflux_postgres_app.add_payload(
    "path_traversal_via_cookie_singular",
    # First command in Cookie list gets used.
    safe_request=Request("/api/commands/executeFromCookie", method='GET', headers={'Cookie': 'command=john'}),
    unsafe_request=Request("/api/commands/executeFromCookie", method='GET', headers={'Cookie': 'command=|sleep'})
)
spring_boot_4_webflux_postgres_app.add_payload(
    "path_traversal_via_cookie",
    # First command in Cookie list gets used.
    safe_request=Request("/api/commands/executeFromCookie", method='GET', headers={'Cookie': 'command=john;command=123;command=|sleep'}),
    unsafe_request=Request("/api/commands/executeFromCookie", method='GET', headers={'Cookie': 'command=|sleep;command=john'})
)
spring_boot_4_webflux_postgres_app.add_payload(
    "path_traversal_via_cookie_all_same",
    safe_request=Request("/api/commands/executeFromCookie", method='GET', headers={'Cookie': 'command=john;command=|sleep;command=john'}),
    unsafe_request=Request("/api/commands/executeFromCookie", method='GET', headers={'Cookie': 'command=|sleep;command=|sleep'}),
)

# Routes are only discovered if Zen can read the response status, which uses a different API on Spring 7.
spring_boot_4_webflux_postgres_app.test_route_discovery("/benchmark")
spring_boot_4_webflux_postgres_app.test_all_payloads()
spring_boot_4_webflux_postgres_app.test_blocking()
spring_boot_4_webflux_postgres_app.test_rate_limiting()
