"""Generate loopback-only TLS identities for isolated APKs and their local joint server."""
import argparse
import fcntl
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


def openssl(*args: str | Path) -> None:
    subprocess.run(["openssl", *args], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)


def prepare(destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    with (destination.parent / ".first-release-test-tls.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        existing = ("host/ca.pem", "host/server.pem", "host/server-key.pem", "res/raw/dayforge_loopback_ca.pem",
                    "assets/dayforge-loopback.der", "assets/dayforge-loopback-key.der")
        if all((destination / name).is_file() for name in existing):
            try:
                openssl("x509", "-checkend", "86400", "-noout", "-in", destination / "host/server.pem")
                openssl("verify", "-x509_strict", "-purpose", "sslserver", "-CAfile",
                        destination / "host/ca.pem", destination / "host/server.pem")
                names = subprocess.check_output(["openssl", "x509", "-in", destination / "host/server.pem",
                                                 "-noout", "-ext", "subjectAltName"], text=True)
                if "DNS:nas.dayforge.invalid" in names:
                    return
            except subprocess.CalledProcessError:
                pass
        with tempfile.TemporaryDirectory(dir=destination.parent) as temp:
            stage = Path(temp)
            new = stage / "generated"
            host = new / "host"
            raw = new / "res/raw"
            assets = new / "assets"
            for folder in (host, raw, assets):
                folder.mkdir(parents=True)
            ca_key = stage / "issuer.key"
            csr = stage / "server.csr"
            extensions = stage / "openssl.cnf"
            extensions.write_text(
                "[req]\ndistinguished_name=dn\n[dn]\n"
                "[issuer]\nbasicConstraints=critical,CA:TRUE,pathlen:0\nkeyUsage=critical,keyCertSign\n"
                "subjectKeyIdentifier=hash\n"
                "[server]\nbasicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\n"
                "subjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid:always\n"
                "extendedKeyUsage=serverAuth\nsubjectAltName=IP:127.0.0.1,IP:::1,DNS:localhost,DNS:nas.dayforge.invalid\n"
            )
            openssl("req", "-new", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "30", "-sha256",
                    "-subj", "/CN=DayForge isolated loopback CA", "-keyout", ca_key, "-out", host / "ca.pem",
                    "-config", extensions, "-extensions", "issuer")
            openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-keyout", host / "server-key.pem",
                    "-out", csr, "-subj", "/CN=localhost", "-config", extensions)
            openssl("x509", "-req", "-in", csr, "-CA", host / "ca.pem", "-CAkey", ca_key, "-CAcreateserial",
                    "-days", "29", "-sha256", "-extfile", extensions, "-extensions", "server", "-out", host / "server.pem")
            openssl("x509", "-in", host / "server.pem", "-outform", "DER", "-out", assets / "dayforge-loopback.der")
            openssl("pkcs8", "-topk8", "-nocrypt", "-in", host / "server-key.pem", "-outform", "DER",
                    "-out", assets / "dayforge-loopback-key.der")
            shutil.copyfile(host / "ca.pem", raw / "dayforge_loopback_ca.pem")
            if destination.exists():
                # Retire only this generator's known outputs. Preserve unrelated build artifacts.
                for name in existing:
                    (destination / name).parent.mkdir(parents=True, exist_ok=True)
                    os.replace(new / name, destination / name)
            else:
                new.rename(destination)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("build_directory", type=Path)
    prepare(parser.parse_args().build_directory / "first-release-test-tls")
