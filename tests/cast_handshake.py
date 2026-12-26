"""Run against a foreground AirCast TV: python3 tests/cast_handshake.py TV_IP [PORT]."""

import os
import socket
import ssl
import struct
import subprocess
import sys
import time


def check_lifetime(der):
    dates = subprocess.check_output(
        ["openssl", "x509", "-inform", "DER", "-noout", "-dates"], input=der, text=False
    ).decode().splitlines()
    start, end = [ssl.cert_time_to_seconds(s.split("=", 1)[1]) for s in dates]
    assert start <= time.time() < end, dates
    assert end - start <= 4 * 86400, f"Peer certificate has excessive lifetime: {dates}"


def field(number, payload):
    # Request fields in this test are all shorter than 128 bytes.
    assert len(payload) < 128
    return bytes([number * 8 + 2, len(payload)]) + payload


def exchange(stream, namespace, payload, binary):
    msg = (b"\x08\x00" + field(2, b"sender-0") + field(3, b"receiver-0")
           + field(4, b"urn:x-cast:com.google.cast.tp." + namespace)
           + bytes([0x28, int(binary)]) + field(7 if binary else 6, payload))
    stream.write(struct.pack(">I", len(msg)) + msg)
    stream.flush()
    size, = struct.unpack(">I", stream.read(4))
    assert 0 < size < 1048576
    reply = stream.read(size)
    assert len(reply) == size
    return reply


def check_receiver(host, port):
    # Inspect the receiver's self-signed leaf. This is not Google device attestation.
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    with socket.create_connection((host, port), timeout=10) as raw, \
            context.wrap_socket(raw, server_hostname=host) as tls, tls.makefile("rwb") as stream:
        check_lifetime(tls.getpeercert(binary_form=True))
        nonce = os.urandom(16)
        challenge = field(1, b"\x08\x01" + field(2, nonce) + b"\x18\x01")
        response = exchange(stream, b"deviceauth", challenge, True)
        # AuthResponse.sender_nonce (5) followed by hash_algorithm (6), SHA256 = 1.
        assert field(5, nonce) + b"\x30\x01" in response, "Missing nonce or wrong hash enum"
        assert b"PONG" in exchange(stream, b"heartbeat", b'{"type":"PING"}', False)
        print("Cast TLS lifetime, DeviceAuth nonce/SHA256 and heartbeat OK")


if __name__ == "__main__":
    check_receiver(sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else 8009)
