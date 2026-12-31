#!/usr/bin/env bash
set -euo pipefail
dir="${1:?fixture directory required}"
mkdir -p "$dir" smoke/build/generated/arneSmokeRes/{raw,xml}
umask 077
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -keyout "$dir/ca.key" -out "$dir/ca.pem" \
  -subj '/CN=ARNE synthetic fixture CA' -addext basicConstraints=critical,CA:TRUE -addext keyUsage=critical,keyCertSign,cRLSign
openssl req -new -newkey rsa:2048 -nodes -keyout "$dir/server.key" -out "$dir/server.csr" -subj '/CN=10.0.2.2'
printf '%s\n' 'basicConstraints=critical,CA:FALSE' 'keyUsage=critical,digitalSignature,keyEncipherment' \
  'extendedKeyUsage=serverAuth' 'subjectAltName=IP:10.0.2.2,IP:127.0.0.1' > "$dir/server.ext"
openssl x509 -req -in "$dir/server.csr" -CA "$dir/ca.pem" -CAkey "$dir/ca.key" -CAcreateserial -days 1 \
  -extfile "$dir/server.ext" -out "$dir/server.pem"
cp "$dir/ca.pem" smoke/build/generated/arneSmokeRes/raw/arne_fixture_ca.pem
cat > smoke/build/generated/arneSmokeRes/xml/arne_smoke_network.xml <<'XML'
<network-security-config>
  <domain-config cleartextTrafficPermitted="false">
    <domain includeSubdomains="false">10.0.2.2</domain>
    <trust-anchors><certificates src="@raw/arne_fixture_ca"/></trust-anchors>
  </domain-config>
</network-security-config>
XML
# Regression: only the exact emulator fixture IP trusts the synthetic CA. Lint also
# checks the explicit includeSubdomains attribute; never add a base/debug override.
python3 - smoke/build/generated/arneSmokeRes/xml/arne_smoke_network.xml <<'PY'
import sys
import xml.etree.ElementTree as ET

root = ET.parse(sys.argv[1]).getroot()
assert root.tag == "network-security-config" and not root.attrib
assert len(root) == 1 and root[0].tag == "domain-config"
config = root[0]
assert config.attrib == {"cleartextTrafficPermitted": "false"}
assert len(config) == 2
domain, anchors = config
assert domain.tag == "domain" and domain.text == "10.0.2.2"
assert domain.attrib == {"includeSubdomains": "false"}
assert anchors.tag == "trust-anchors" and not anchors.attrib and len(anchors) == 1
assert anchors[0].tag == "certificates"
assert anchors[0].attrib == {"src": "@raw/arne_fixture_ca"}
PY
