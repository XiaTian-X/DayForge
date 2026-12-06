import socket
import ssl
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from tools.first_release_test_tls import prepare


class FirstReleaseTestTlsTest(unittest.TestCase):
    def test_generated_identity_is_accepted_by_strict_joint_peer_and_reused_by_gradle(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp) / "first-release-test-tls"
            prepare(root)
            host = root / "host"
            cert = (host / "server.pem").read_bytes()
            self.assertEqual((host / "ca.pem").read_bytes(), (root / "res/raw/dayforge_loopback_ca.pem").read_bytes())
            server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            server.load_cert_chain(host / "server.pem", host / "server-key.pem")
            client = ssl.create_default_context(cafile=host / "ca.pem")
            client.verify_flags |= ssl.VERIFY_X509_STRICT

            def acknowledge(sock):
                with server.wrap_socket(sock, server_side=True) as connection:
                    self.assertEqual(b"?", connection.recv(1))
                    connection.sendall(b"!")
            outgoing, incoming = socket.socketpair()
            with outgoing, incoming, ThreadPoolExecutor(max_workers=1) as executor:
                outgoing.settimeout(5)
                incoming.settimeout(5)
                reply = executor.submit(acknowledge, incoming)
                with client.wrap_socket(outgoing, server_hostname="127.0.0.1") as connection:
                    connection.sendall(b"?")
                    self.assertEqual(b"!", connection.recv(1))
                reply.result(timeout=5)

            prepare(root)
            self.assertEqual(cert, (host / "server.pem").read_bytes())
