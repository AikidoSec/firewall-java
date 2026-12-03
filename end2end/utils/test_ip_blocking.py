from http.client import HTTPConnection
from urllib.parse import urlsplit

import requests
from utils.assert_equals import assert_eq

def test_ip_blocking(url):
    # Allowed IP :
    res = requests.get(url, headers={
        'X-Forwarded-For': "192.168.1.1"
    })
    assert_eq(res.status_code, equals=200)

    # Blocked IP :
    res = requests.get(url, headers={
        'X-Forwarded-For': "1.2.3.4"
    })
    assert_eq(res.status_code, equals=403)
    assert_eq(res.text, equals="Your IP address is blocked. Reason: geo restrictions (Your IP: 1.2.3.4)")

    # More complex X-Forwarded-For :
    res = requests.get(url, headers={
        'X-Forwarded-For': "invalid.ip.here.now, 1.2.3.4 "
    })
    assert_eq(res.status_code, equals=403)
    assert_eq(res.text, equals="Your IP address is blocked. Reason: geo restrictions (Your IP: 1.2.3.4)")

    # More complex but safe X-Forwarded-For :
    res = requests.get(url, headers={
        'X-Forwarded-For': "invalid.ip.here.now, 192.168.1.1 "
    })
    assert_eq(res.status_code, equals=200)

    res = requests.get(url, headers={
        'X-Forwarded-For': "9.9.9.9, 1.2.3.4"
    })
    assert_eq(res.status_code, equals=403)
    assert_eq(res.text, equals="Your IP address is blocked. Reason: geo restrictions (Your IP: 1.2.3.4)")

    res = requests.get(url, headers={
        'X-Forwarded-For': "1.2.3.4, 9.9.9.9"
    })
    assert_eq(res.status_code, equals=200)

    # It should work with an empty X-Forwarded-For
    res = requests.get(url, headers={
        'X-Forwarded-For': ""
    })
    assert_eq(res.status_code, equals=200)

    # Monitored IP
    res = requests.get(url, headers={
        'X-Forwarded-For': "5.6.7.8"
    })
    assert_eq(res.status_code, equals=200)


def test_repeated_forwarded_for(url):
    # With default proxy trust, the rightmost non-private IP is selected.
    # Put the blocked IP in each field in turn to catch either field being dropped.
    host = urlsplit(url).netloc
    for first, second in (
        ("9.9.9.9", "1.2.3.4"),
        ("9.9.9.9, 1.2.3.4", "192.168.1.1"),
    ):
        for header_values in ((first, second), (f"{first}, {second}",)):
            # HTTPConnection lets us send repeated field lines on the wire.
            connection = HTTPConnection(host, timeout=5)
            try:
                connection.putrequest("GET", "/")
                for value in header_values:
                    connection.putheader("X-Forwarded-For", value)
                connection.endheaders()

                response = connection.getresponse()
                assert_eq(response.status, equals=403)
                assert_eq(
                    response.read().decode(),
                    equals="Your IP address is blocked. Reason: geo restrictions (Your IP: 1.2.3.4)",
                )
            finally:
                connection.close()
