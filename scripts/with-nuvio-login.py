#!/usr/bin/env python3
"""Run the requested Gradle tasks with Nuvio's public Android client configuration."""
import base64
import json
import os
import sys
import urllib.request
from pathlib import Path

root = Path(__file__).resolve().parents[1]
url = "https://api.nuvio.tv"
endpoint = url + "/.well-known/nuvio"
with urllib.request.urlopen(endpoint, timeout=15) as response:
    if response.geturl() != endpoint:
        sys.exit("Unexpected discovery redirect")
    config = json.loads(response.read(65536))
if (config.get("service") != "nuvio" or config.get("version") != 1
        or config.get("backend_url") != url or not config["capabilities"]["email_password_auth"]):
    sys.exit("Unexpected Nuvio service configuration")
key = config["publishable_key"]
if not key.startswith("sb_publishable_"):
    payload = json.loads(base64.urlsafe_b64decode(key.split(".")[1] + "==="))
    if payload.get("role") != "anon":
        sys.exit("Expected a public client key")
if not key or not all(c.isascii() and (c.isalnum() or c in "._-") for c in key):
    sys.exit("Invalid client key format")
os.chdir(root)
properties = root / "local.properties"
if not properties.exists():
    properties.touch()
if any(line.strip().startswith("NUVIO_SUPABASE_") for line in properties.read_text().splitlines()):
    sys.exit("Existing server configuration in local.properties. Use gradlew directly.")
os.environ.update(NUVIO_SUPABASE_URL=url, NUVIO_SUPABASE_ANON_KEY=key, NUVIO_SUPABASE_FALLBACK_URL="")
os.execv("./gradlew", ["./gradlew", *sys.argv[1:]])
