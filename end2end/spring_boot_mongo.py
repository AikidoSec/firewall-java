import time
import os
from uuid import uuid4

from utils import App, Request, assert_eq


app = App(8106, event_url=os.environ.get("AIKIDO_ENDPOINT", "http://localhost:5000"))
app.event_handler.reset()

# An absent account keeps the result independent of database fixtures.
email = f"missing-e2e-{uuid4()}@example.com"
ordinary = Request("/vulnerableLogin", body={"email": email, "password": "unused"})
operator = Request("/vulnerableLogin", body={"email": email, "password": {"$eq": "unused"}})

assert_eq(ordinary.execute(app.urls["enabled"]), equals=400)
assert_eq(operator.execute(app.urls["disabled"]), equals=400)
assert_eq(operator.execute(app.urls["enabled"]), equals=500)

deadline = time.monotonic() + 30
while time.monotonic() < deadline:
    attacks = app.event_handler.fetch_attacks()
    if attacks:
        break
    time.sleep(1)
else:
    raise AssertionError("MongoDB attack was not reported")

assert_eq(len(attacks), equals=1)
assert_eq(attacks[0]["request"]["route"], equals="/vulnerableLogin")
attack = attacks[0]["attack"]
assert_eq(attack["kind"], equals="nosql_injection")
assert_eq(attack["operation"], equals="MongoCollection.countDocuments")
assert_eq(attack["source"], equals="body")
assert_eq(attack["path"], equals=".password")
assert_eq(attack["blocked"], equals=True)
print("Verified SpringBootMongo request capture, blocking, and attack reporting")
