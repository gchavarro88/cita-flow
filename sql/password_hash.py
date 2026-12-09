"""Generate a hash accepted by Spring Security's PBKDF2 v5.8 encoder."""

import getpass
import hashlib
import secrets

password = getpass.getpass("Contraseña: ")
if not 12 <= len(password) <= 128 or not password.strip():
    raise SystemExit("La contraseña debe tener entre 12 y 128 caracteres.")
salt = secrets.token_bytes(16)
digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 310_000)
print((salt + digest).hex())
