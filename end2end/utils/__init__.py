import time
import requests

from .EventHandler import EventHandler
from .assert_equals import assert_eq
from .request import Request
from .test_bot_blocking import test_bot_blocking
from .test_ip_blocking import test_ip_blocking
from .test_ratelimiting import test_ratelimiting, test_ratelimiting_per_user
from .test_payloads_safe_vs_unsafe import test_payloads_safe_vs_unsafe

class App:
    def __init__(self, port, event_url="http://localhost:5000"):
        self.urls = {
            "enabled": f"http://localhost:{port}",
            "disabled": f"http://localhost:{port + 1}"
        }
        self.payloads = {}
        self.event_handler = EventHandler(event_url)
        if not wait_until_live(self.urls["enabled"]):
            raise Exception(self.urls["enabled"] + " is not turning on.")
        if not wait_until_live(self.urls["disabled"]):
            raise Exception(self.urls["disabled"] + " is not turning on.")

    def add_payload(self,key, safe_request, unsafe_request=None, test_event=None, test_request=None):
        self.payloads[key] = {
            "safe": safe_request,
            "unsafe": unsafe_request,
            "test_event": test_event,
            "test_request": test_request
        }

    def test_payload(self, key):
        if key not in self.payloads:
            raise Exception("Payload " + key + " not found.")
        payload = self.payloads.get(key)

        self.event_handler.reset()
        test_payloads_safe_vs_unsafe(payload, self.urls)
        print("✅ Tested payload: " + key)

        reported_event = None
        if payload["test_event"] or payload["test_request"]:
            time.sleep(5)
            attack_events = self.event_handler.fetch_attacks()
            assert_eq(len(attack_events), equals=1)
            reported_event = attack_events[0]

        if payload["test_event"]:
            for k, v in payload["test_event"].items():
                if k == "user_id":  # exemption rule for user ids
                    assert_eq(reported_event["attack"]["user"]["id"], v)
                else:
                    assert_eq(reported_event["attack"][k], equals=v)
            print("✅ Tested accurate event[attack] reporting for: " + key)
        if payload["test_request"]:
            for k, v in payload["test_request"].items():
                assert_eq(reported_event["request"][k], equals=v)
            print("✅ Tested accurate event[request] reporting for: " + key)

    def test_all_payloads(self):
        for key in self.payloads.keys():
            self.test_payload(key)

    def test_dependency_detection(self, dependency_name, timeout=75, excluded_dependencies=()):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            names = {
                package["name"]
                for heartbeat in self.event_handler.fetch_heartbeats()
                for package in heartbeat.get("packages", [])
            }
            unexpected = names.intersection(excluded_dependencies)
            assert not unexpected, f"Unexpected runtime dependencies: {sorted(unexpected)}"
            if dependency_name in names:
                print("✅ Detected loaded dependency: " + dependency_name)
                return
            time.sleep(1)
        raise AssertionError("Loaded dependency was not reported: " + dependency_name)

    def test_route_discovery(self, route, timeout=170):
        """Call this first: the default timeout covers the heartbeats sent 30s and 150s after startup."""
        res = requests.get(self.urls["enabled"] + route, timeout=5)
        assert_eq(res.status_code, equals=200)

        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            routes = {
                (entry["method"], entry["path"])
                for heartbeat in self.event_handler.fetch_heartbeats()
                for entry in heartbeat.get("routes", [])
            }
            if ("GET", route) in routes:
                print("✅ Discovered route: " + route)
                return
            time.sleep(1)
        raise AssertionError("Route was not reported in a heartbeat: " + route)

    def test_blocking(self):
        test_bot_blocking(self.urls["enabled"])
        print("✅ Tested bot blocking")
        test_ip_blocking(self.urls["enabled"])
        print("✅ Tested IP Blocking")

    def test_rate_limiting(self, route="/test_ratelimiting_1"):
        test_ratelimiting(self.urls["enabled"] + route)
        print("✅ Tested rate-limiting")
        test_ratelimiting_per_user(self.urls["enabled"] + route)
        print("✅ Tested rate-limiting (User)")

def wait_until_live(url):
    for i in range(10):
        try:
            res = requests.get(url, timeout=5)
            if res.status_code == 200:
                print("Server is live: " + url)
                return True
            else:
                print("Status code " + str(res.status_code) + " for " + url)
        except requests.RequestException as e:
            print(f"Request failed: {e}")
        time.sleep(5)
    return False
