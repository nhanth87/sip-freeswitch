#!/bin/bash
# Lab certificate of the open5gs MME (external test client), created on this machine and git-ignored.
# freeDiameter will not start without a certificate whose CN is its Identity (mme.epc.lab), even though the S6a link
# itself runs without TLS in the lab. Never use this certificate outside a lab.
#
#   epc/loadtest/open5gs/gen-lab-certs.sh           create it if missing
#   epc/loadtest/open5gs/gen-lab-certs.sh --force   replace it
set -euo pipefail
dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/config/tls"
if [ -s "$dir/mme.key" ] && [ -s "$dir/mme.crt" ] && [ -s "$dir/ca.crt" ] && [ "${1:-}" != --force ]; then
  echo "lab certificate present: $dir (use --force to replace it)"
  exit 0
fi
umask 077
mkdir -p "$dir"
openssl req -x509 -newkey rsa:2048 -nodes -sha256 -days 825 -subj "/CN=mme.epc.lab" \
  -addext "subjectAltName=DNS:mme.epc.lab" -keyout "$dir/mme.key" -out "$dir/mme.crt" 2>/dev/null
cp "$dir/mme.crt" "$dir/ca.crt"   # self-signed: the certificate is its own CA
chmod 600 "$dir/mme.key"; chmod 644 "$dir/mme.crt" "$dir/ca.crt"
echo "lab certificate created: $dir (CN=mme.epc.lab, 825 days)"
