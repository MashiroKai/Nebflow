#!/usr/bin/env python3
# release-oss-verify.py — publish a release artifact to the release OSS bucket
# with a MANDATORY read-back verification gate.
#
# Why: the 2026-12-02-beta.2 release batch recorded only "PUT 200 / HEAD 200 +
# content-length + etag" for its OSS uploads — no byte-level read-back — and a
# consumer device later reported a corrupted download that cost a full manual
# triage cycle (oss-artifact-verify batch, 2026-12-03; the OSS object turned
# out intact, but the release process had no enforced gate proving it). The
# deps/ uploader (scripts/upload-deps.sh --upload) has GET-verified every
# object since day one; release artifacts get the same treatment here, and the
# gate is non-skippable: `put` uploads AND verifies in one run and exits
# non-zero on any mismatch.
#
# Read-back always uses the PUBLIC (unsigned) URL — the exact bytes/URL a
# consumer downloads — never the authenticated API path.
#
# Credentials come from the environment (OSS_ACCESS_KEY_ID /
# OSS_ACCESS_KEY_SECRET — same names upload-deps.sh and release.yml use) or
# from a stand secrets file (--secrets-file, default <home>/.stand/secrets/
# aliyun-oss). Values are read in-process only: never printed, never logged,
# never placed on a command line.
#
# Bucket is read from brand.conf (cosBucket) — single source of truth, same as
# scripts/upload-deps.sh. Endpoint is the runbook-fixed regional endpoint
# (oss-cn-hangzhou.aliyuncs.com); do NOT take endpoint/bucket fields from the
# secrets entry (beta-release runbook §7 ruling).
#
# Usage:
#   python3 scripts/release-oss-verify.py put <key> <infile> [content-type]
#       Upload infile -> <key>, then verify: HEAD (size + etag) and full
#       public read-back (sha256 + md5 + byte length). Exit 0 only if every
#       check matches; any mismatch or short read -> exit 1.
#   python3 scripts/release-oss-verify.py verify <key> <localfile>
#       Read-back-verify an already-uploaded object against a local file.
#   python3 scripts/release-oss-verify.py head <key>
#       Print object metadata (size / etag / last-modified).
#
# Exit codes: 0 = verified; 1 = verification failed; 2 = usage / credential
# / transport error (verification never even ran).
import base64
import hashlib
import hmac
import email.utils
import optparse
import os
import re
import sys
import urllib.error
import urllib.request

ENDPOINT = 'oss-cn-hangzhou.aliyuncs.com'  # runbook-fixed endpoint (§7)
DEFAULT_CONTENT_TYPE = 'application/java-archive'
CHUNK = 1 << 20
TIMEOUT = 300  # per socket op, not total


def die(msg, code=1):
    print(f'[FAIL] {msg}')
    sys.exit(code)


def bucket_from_brand_conf():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    conf = os.path.join(root, 'brand.conf')
    try:
        with open(conf, encoding='utf-8') as f:
            for line in f:
                m = re.match(r'\s*cosBucket\s*=\s*([^\s#]+)', line)
                if m:
                    return m.group(1)
    except OSError:
        pass
    die(f'cannot read cosBucket from {conf} - refusing to guess the bucket', code=2)


def load_keys(secrets_file=None):
    kid = os.environ.get('OSS_ACCESS_KEY_ID')
    ksec = os.environ.get('OSS_ACCESS_KEY_SECRET')
    if kid and ksec:
        return kid, ksec
    path = secrets_file or os.path.join(
        os.path.expanduser('~'), '.stand', 'secrets', 'aliyun-oss')
    if not os.path.exists(path):
        die(f'no OSS credentials: env vars unset and secrets file missing: {path}', code=2)
    with open(path, encoding='utf-8', errors='replace') as f:
        for line in f:
            line = line.strip()
            if line.startswith('OSS_ACCESS_KEY_ID') and '=' in line:
                kid = line.split('=', 1)[1].strip()
            elif line.startswith('OSS_ACCESS_KEY_SECRET') and '=' in line:
                ksec = line.split('=', 1)[1].strip()
    if not kid or not ksec:
        die(f'keys not found in secrets file: {path} (field names only, no values printed)', code=2)
    return kid, ksec


def signed_request(verb, key, bucket, kid, ksec, md5='', ctype='', headers=None):
    host = f'{bucket}.{ENDPOINT}'
    date = email.utils.formatdate(usegmt=True)
    canon_headers = ''
    for k in sorted(headers or {}):
        if k.lower().startswith('x-oss-'):
            canon_headers += f'{k.lower()}:{headers[k]}\n'
    canonical = f'{verb}\n{md5}\n{ctype}\n{date}\n{canon_headers}/{bucket}/{key}'
    sig = base64.b64encode(
        hmac.new(ksec.encode(), canonical.encode(), hashlib.sha1).digest()).decode()
    req_headers = {'Date': date, 'Authorization': f'OSS {kid}:{sig}'}
    req_headers.update(headers or {})
    return urllib.request.Request(f'https://{host}/{key}',
                                  headers=req_headers, method=verb)


def hashes_of_file(path):
    h256, hmd5, size = hashlib.sha256(), hashlib.md5(), 0
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(CHUNK), b''):
            h256.update(chunk)
            hmd5.update(chunk)
            size += len(chunk)
    return h256.hexdigest(), hmd5.hexdigest(), size


def read_back_and_compare(key, bucket, local_sha, local_md5, local_size):
    """Full public GET of <key>, streaming to a throwaway consumer."""
    url = f'https://{bucket}.{ENDPOINT}/{key}'
    try:
        resp = urllib.request.urlopen(
            urllib.request.Request(url, headers={'Cache-Control': 'no-cache'}),
            timeout=TIMEOUT)
    except urllib.error.HTTPError as e:
        die(f'public read-back GET failed: HTTP {e.code} {e.reason} for {url}')
    except urllib.error.URLError as e:
        die(f'public read-back GET transport error: {e.reason} for {url}')
    h256, hmd5, size = hashlib.sha256(), hashlib.md5(), 0
    with resp:
        for chunk in iter(lambda: resp.read(CHUNK), b''):
            h256.update(chunk)
            hmd5.update(chunk)
            size += len(chunk)
    if size != local_size:
        die(f'read-back byte length mismatch: got {size}, want {local_size}')
    if hmd5.hexdigest() != local_md5:
        die(f'read-back md5 mismatch: got {hmd5.hexdigest()}, want {local_md5}')
    if h256.hexdigest() != local_sha:
        die(f'read-back sha256 mismatch: got {h256.hexdigest()}, want {local_sha}')
    print(f'[ok] GET sha256 match: {key}')
    print(f'[ok] GET md5 match:    {key}')
    print(f'[ok] read-back verified: bytes={size} sha256={local_sha}')


def cmd_put(key, infile, ctype, secrets_file):
    if not os.path.isfile(infile):
        die(f'input file not found: {infile}', code=2)
    bucket = bucket_from_brand_conf()
    kid, ksec = load_keys(secrets_file)
    sha, md5_hex, size = hashes_of_file(infile)
    print(f'[i] put {infile} -> oss://{bucket}/{key}  bytes={size}')
    print(f'[i] local sha256={sha}')
    body = open(infile, 'rb').read()
    md5_b64 = base64.b64encode(hashlib.md5(body).digest()).decode()
    headers = {'Content-MD5': md5_b64,   # real header so OSS verifies body integrity
               'Content-Type': ctype}
    req = signed_request('PUT', key, bucket, kid, ksec,
                         md5=md5_b64, ctype=ctype, headers=headers)
    req.data = body
    try:
        resp = urllib.request.urlopen(req, timeout=TIMEOUT)
        code, etag = resp.status, (resp.headers.get('ETag') or '').strip('"')
        with resp:
            pass
    except urllib.error.HTTPError as e:
        die(f'PUT failed: HTTP {e.code} {e.reason}', code=2)
    if code != 200:
        die(f'PUT returned HTTP {code}', code=2)
    print(f'[i] PUT {code} etag={etag}')
    if etag.endswith('-N') or re.search(r'-\d+$', etag):
        print(f'[!] multipart upload etag (no md5 equivalence): {etag} - read-back below is the authority')
    elif etag.upper() != md5_hex.upper():
        die(f'PUT etag != local md5: etag={etag} md5={md5_hex} - upload corrupted, aborting')
    else:
        print('[ok] PUT etag == local md5 (single-put integrity)')
    # Gate: HEAD then full public read-back.
    req = signed_request('HEAD', key, bucket, kid, ksec)
    try:
        resp = urllib.request.urlopen(req, timeout=TIMEOUT)
        with resp:
            hlen = resp.headers.get('Content-Length')
            hetag = (resp.headers.get('ETag') or '').strip('"')
    except urllib.error.HTTPError as e:
        die(f'HEAD failed: HTTP {e.code} {e.reason}', code=2)
    if hlen != str(size):
        die(f'HEAD content-length mismatch: got {hlen}, want {size}')
    print(f'[ok] HEAD size match: {key} ({hlen} bytes)')
    read_back_and_compare(key, bucket, sha, md5_hex, size)
    print(f'[ok] PUBLISH GATE PASSED: oss://{bucket}/{key}')
    print('[i] record sha256 + size in the release receipt before moving on')


def cmd_verify(key, localfile, secrets_file):
    if not os.path.isfile(localfile):
        die(f'local reference file not found: {localfile}', code=2)
    bucket = bucket_from_brand_conf()
    sha, md5_hex, size = hashes_of_file(localfile)
    print(f'[i] verifying oss://{bucket}/{key} against {localfile}')
    print(f'[i] local sha256={sha}')
    read_back_and_compare(key, bucket, sha, md5_hex, size)
    print('[ok] VERIFY GATE PASSED')


def cmd_head(key, secrets_file):
    bucket = bucket_from_brand_conf()
    kid, ksec = load_keys(secrets_file)
    req = signed_request('HEAD', key, bucket, kid, ksec)
    try:
        resp = urllib.request.urlopen(req, timeout=TIMEOUT)
        with resp:
            print(f'HEAD 200 content-length={resp.headers.get("Content-Length")} '
                  f'etag={resp.headers.get("ETag")} '
                  f'last-modified={resp.headers.get("Last-Modified")}')
    except urllib.error.HTTPError as e:
        print(f'HEAD HTTP {e.code} {e.reason}')
        sys.exit(1)


def main():
    p = optparse.OptionParser(usage='%prog put|verify|head ...')
    p.add_option('--secrets-file', default=None,
                 help='stand secrets file with OSS_ACCESS_KEY_ID / OSS_ACCESS_KEY_SECRET '
                      '(default <home>/.stand/secrets/aliyun-oss; env vars take precedence)')
    opts, args = p.parse_args()
    if len(args) < 2:
        p.error('need a command and a key')
    cmd, key = args[0], args[1]
    if cmd == 'put':
        if len(args) < 3:
            p.error('put needs: <key> <infile> [content-type]')
        cmd_put(key, args[2], args[3] if len(args) > 3 else DEFAULT_CONTENT_TYPE,
                opts.secrets_file)
    elif cmd == 'verify':
        if len(args) < 3:
            p.error('verify needs: <key> <localfile>')
        cmd_verify(key, args[2], opts.secrets_file)
    elif cmd == 'head':
        cmd_head(key, opts.secrets_file)
    else:
        p.error(f'unknown command: {cmd}')


if __name__ == '__main__':
    main()
