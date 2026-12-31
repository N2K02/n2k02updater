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
    <domain>10.0.2.2</domain>
    <trust-anchors><certificates src="@raw/arne_fixture_ca"/></trust-anchors>
  </domain-config>
</network-security-config>
XML
