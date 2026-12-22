from utils import App, Request
from utils.test_custom_events import test_custom_events

spring_boot_4_postgres_app = App(8110)

spring_boot_4_postgres_app.add_payload("sql",
    safe_request=Request("/api/pets/create", body={"name": "Bobby"}),
    unsafe_request=Request("/api/pets/create", body={"name": "Malicious Pet', 'Gru from the Minions') -- "}),
    test_request={"route": "/api/pets/create"}
)
spring_boot_4_postgres_app.add_payload("command injection",
    safe_request=Request("/api/commands/execute/Johnny", method='GET'),
    unsafe_request=Request("/api/commands/execute/%27%3B%20sleep%202%3B%20%23%20", method='GET'),
)
spring_boot_4_postgres_app.add_payload("server-side request forgery",
    safe_request=Request("/api/requests/get", data_type='form', body={"url": "https://aikido.dev/"}),
    unsafe_request=Request("/api/requests/get", data_type='form', body={"url": "http://localhost:5000"})
)
spring_boot_4_postgres_app.add_payload("path traversal",
    safe_request=Request("/api/files/read", data_type='form', body={"fileName": "README.md"}),
    unsafe_request=Request("/api/files/read", data_type='form', body={"fileName": "./../databases/docker-compose.yml"})
)

spring_boot_4_postgres_app.test_dependency_detection(
    "tools.jackson.core:jackson-databind",
    excluded_dependencies=("net.bytebuddy:byte-buddy", "com.google.code.gson:gson", "com.example:demo"),
)
spring_boot_4_postgres_app.test_all_payloads()
spring_boot_4_postgres_app.test_blocking()
spring_boot_4_postgres_app.test_rate_limiting()

test_custom_events(spring_boot_4_postgres_app.urls["enabled"], spring_boot_4_postgres_app.event_handler)
print("✅ Tested custom events")
