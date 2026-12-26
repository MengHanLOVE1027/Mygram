#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="${TLS_OUT:-$ROOT/target/release/data/tls}"
mkdir -p "$OUT_DIR"
cd "$OUT_DIR"

if [ ! -f ca.key ] || [ ! -f ca.pem ]; then
  openssl genrsa -out ca.key 4096
  openssl req -x509 -new -key ca.key -sha256 -days 3650 \
    -subj "/C=CN/O=Mygram/CN=Mygram Private CA" \
    -addext "basicConstraints=critical,CA:TRUE" \
    -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -out ca.pem
  echo "[gen_cert] created new CA"
else
  echo "[gen_cert] reusing existing CA"
fi

openssl genrsa -out server.key 2048
openssl req -new -key server.key -subj "/C=CN/O=Mygram/CN=Mygram Server" -out server.csr

SAN="IP:127.0.0.1,DNS:localhost"
HOSTS="${TLS_HOSTS:-}"
LAN_IP="$(hostname -I 2>/dev/null | awk '{print $1}')"
if [ -n "$LAN_IP" ]; then HOSTS="$HOSTS,$LAN_IP"; fi
if [ -n "$HOSTS" ]; then
  IFS=',' read -ra ITEMS <<< "$HOSTS"
  for h in "${ITEMS[@]}"; do
    h="$(echo "$h" | xargs)"
    [ -z "$h" ] && continue
    case "$SAN" in *"$h"*) continue;; esac
    if [[ "$h" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
      SAN="$SAN,IP:$h"
    else
      SAN="$SAN,DNS:$h"
    fi
  done
fi

cat > server.ext <<EOF
basicConstraints=CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=$SAN
EOF

openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out server.pem -days 825 -sha256 -extfile server.ext
chmod 600 server.key ca.key
chmod 644 server.pem ca.pem
rm -f server.csr
echo "[gen_cert] output: $OUT_DIR"
echo "[gen_cert] SAN: $SAN"
openssl x509 -in server.pem -noout -subject -issuer -dates -ext subjectAltName | sed 's/^/  /'