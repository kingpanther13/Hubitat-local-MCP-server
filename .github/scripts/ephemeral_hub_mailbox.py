#!/usr/bin/env python3
"""Ask the hub host to test one revision (docs/ephemeral-hub-e2e.md). Runs in a trusted job only.

  open    starts a mailbox behind a free one of the tunnels in EPHEMERAL_HUB_TUNNELS and publishes a sealed
          pointer to it as a git ref
  wait    blocks until the results arrive, writes their files to --results and says whether they passed
  finish  ends the mailbox, and the run if it is still going

The host finds the ref over anonymous git, reads the sealed request from the mailbox and answers there.
The job has to stay alive until then: a mailbox that stays silent for three minutes ends the run."""
import argparse
import base64
import gzip
import hashlib
import hmac
import http.client
import json
import os
import random
import re
import secrets
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MAGIC = b'HCR1'
MAX_BYTES = 32 * 1024 * 1024  # results travel in one message


class EnvelopeError(ValueError):
    pass


def _key(secret, use, purpose):
    if len(secret) < 32:
        raise EnvelopeError('The shared key must be at least 32 characters')
    return hmac.new(secret.encode(), f'{use}:{purpose}'.encode(), hashlib.sha256)


def _openssl(secret, purpose, data, *extra):
    result = subprocess.run(['openssl', 'enc', '-aes-256-cbc', '-pbkdf2', '-pass', 'env:ENVELOPE_KEY', *extra],
                            input=data, capture_output=True,
                            env={'PATH': os.environ.get('PATH', '/usr/bin:/bin'),
                                 'ENVELOPE_KEY': _key(secret, 'encrypt', purpose).hexdigest()})
    if result.returncode:
        raise EnvelopeError('openssl refused the message')
    return result.stdout


def _tag(secret, purpose, ciphertext):
    return hmac.new(_key(secret, 'sign', purpose).digest(), ciphertext, hashlib.sha256).digest()


def seal(secret, purpose, message):
    ciphertext = _openssl(secret, purpose, json.dumps(message, separators=(',', ':')).encode(), '-salt')
    if len(ciphertext) > MAX_BYTES - 64:
        raise EnvelopeError('The message is too large')
    return MAGIC + _tag(secret, purpose, ciphertext) + ciphertext


def unseal(secret, purpose, data):
    if len(data) > MAX_BYTES or not data.startswith(MAGIC) or len(data) < 52:
        raise EnvelopeError('Not a sealed message')
    tag, ciphertext = data[4:36], data[36:]
    if not hmac.compare_digest(tag, _tag(secret, purpose, ciphertext)):
        raise EnvelopeError('The message was not sealed with this key')
    message = json.loads(_openssl(secret, purpose, ciphertext, '-d'))
    if not isinstance(message, dict):
        raise EnvelopeError('The message is not an object')
    return message


def call(url, data=None, timeout=20, headers=None):
    """(status, headers, body). Raises OSError when there is no answer."""
    parts = urllib.parse.urlsplit(url)
    local = parts.hostname == '127.0.0.1'
    if not local and parts.scheme != 'https':
        raise OSError('not a tunnel address')
    connection = (http.client.HTTPConnection if local else http.client.HTTPSConnection)(parts.netloc, timeout=timeout)
    try:
        connection.request('GET' if data is None else 'POST', parts.path or '/', body=data,
                           headers={'User-Agent': 'ephemeral-hub-mailbox', 'Content-Type': 'application/octet-stream'} | (headers or {}))
        response = connection.getresponse()
        body = response.read(64 * 1024)
        return response.status, response.headers, body
    except http.client.HTTPException as error:
        raise OSError(type(error).__name__) from None
    finally:
        connection.close()


CLOUDFLARED = 'https://github.com/cloudflare/cloudflared/releases/download/2026.9.3/cloudflared-linux-amd64'
CLOUDFLARED_SHA256 = '77e26d8d900e0b8469f416239d14b5f296525fdf79fee6f511ef55609e3fbac2'
FILE = re.compile(r'[A-Za-z0-9][A-Za-z0-9._-]{0,100}')
STATES = ('queued', 'starting', 'testing', 'done', 'failed')
REFS = 'refs/ci-runner/'
TAKEN = 'refs/ci-runner-tunnel/'  # one ref per tunnel in use


def save(path, value):
    temporary = path.with_suffix('.tmp')
    temporary.write_text(json.dumps(value))
    temporary.replace(path)


def load(path):
    return json.loads(path.read_text()) if path.exists() else {}


def answer(box, name):
    """What came for the current request. One to an earlier request can still arrive while asking again."""
    found = load(box / name)
    return found if found.get('id') == load(box / 'mailbox.json').get('id') else {}


def serve(box, port):
    secret = os.environ['EPHEMERAL_HUB_KEY']

    def current():  # asking again changes the id
        return load(box / 'mailbox.json')

    class Mailbox(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def answer(self, status, body=b''):
            self.send_response(status)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def heard(self):
            (box / 'heard').touch()

        def do_GET(self):
            if self.path == '/' + current()['probe']:
                return self.answer(204)
            if self.path == '/request' and (box / 'request.json').exists():
                return self.answer(200, seal(secret, 'request:' + current()['id'], load(box / 'request.json')))
            if self.path == '/state':
                self.heard()
                finished = (box / 'finished').exists()
                self.answer(200, seal(secret, 'state:' + current()['id'], {'finished': finished}))
                if finished:
                    (box / 'told').touch()
                return None
            return self.answer(404)

        def do_POST(self):
            length = int(self.headers.get('Content-Length') or 0)
            if self.path != '/reply' or not 0 < length <= MAX_BYTES:
                return self.answer(404)
            request_id = current()['id']
            try:
                message = unseal(secret, 'reply:' + request_id, self.rfile.read(length))
            except ValueError:
                return self.answer(403)
            self.heard()
            lines = message.pop('lines', None)
            if lines:  # sent again when an answer got lost, so only what is new counts
                known = answer(box, 'live.json').get('lines', [])
                if message.get('first', 0) <= len(known):
                    save(box / 'live.json', {'id': request_id, 'lines': known + lines[len(known) - message['first']:]})
            if answer(box, 'reply.json').get('state') not in ('done', 'failed'):
                save(box / 'reply.json', message | {'id': request_id})
            return self.answer(204)

    server = ThreadingHTTPServer(('127.0.0.1', port), Mailbox)
    (box / 'port').write_text(str(server.server_address[1]))
    server.serve_forever()


def until(seconds, what, check):
    deadline = time.monotonic() + seconds
    while not (value := check()):
        if time.monotonic() >= deadline:
            sys.exit(f'::error::{what} took longer than {seconds} seconds.')
        time.sleep(1)
    return value


def tunnel_binary(box):
    binary = box / 'cloudflared'
    with urllib.request.urlopen(CLOUDFLARED, timeout=120) as response:
        binary.write_bytes(response.read())
    if hashlib.sha256(binary.read_bytes()).hexdigest() != CLOUDFLARED_SHA256:
        sys.exit('::error::The tunnel program does not match its pinned checksum.')
    binary.chmod(0o700)
    return binary


def github(method, path, body=None):
    where = path if path == 'graphql' else f'repos/{os.environ["GITHUB_REPOSITORY"]}' + (path and '/' + path)
    api = urllib.request.Request('https://api.github.com/' + where, method=method,
                                 data=json.dumps(body).encode() if body else None,
                                 headers={'Authorization': 'Bearer ' + os.environ['GH_TOKEN'], 'Accept': 'application/vnd.github+json'})
    with urllib.request.urlopen(api, timeout=30) as response:
        return json.loads(response.read() or b'null')


def withdraw(box):
    """Delete this request's ref, and any that a killed job left behind more than two hours ago."""
    if os.environ.get('GH_TOKEN'):
        try:
            names = [row['ref'].removeprefix(REFS) for row in github('GET', 'git/matching-refs/ci-runner/')]
            mine = (box / 'ref').read_text() if (box / 'ref').exists() else ''
            for name in names:
                if name == mine or not name[:10].isdigit() or int(name[:10]) < time.time() - 7200:
                    github('DELETE', f'git/{REFS}{name}')
        except (OSError, ValueError) as error:
            print(f'::warning::A request ref could not be deleted ({type(error).__name__}).')


def found(path):
    try:
        return github('GET', path)
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise


EMPTY_TREE = '4b825dc642cb6eb9a060e54bf8d69288fbee4904'  # git's own id for a tree with no files
SWAP = 'mutation($input: UpdateRefsInput!) { updateRefs(input: $input) { clientMutationId } }'


def claim(number):
    """Take a tunnel by creating its ref, which only one job can do. The ref names this run, so one that a killed job
    left behind is free again once that run is over. GitHub then swaps it only if it is still the one read here."""
    ref, owner = f'{TAKEN}{number}', f'{os.environ["GITHUB_RUN_ID"]}/{os.environ["GITHUB_RUN_ATTEMPT"]}'
    mine = github('POST', 'git/commits', {'message': owner, 'tree': EMPTY_TREE, 'parents': []})['sha']
    try:
        github('POST', 'git/refs', {'ref': ref, 'sha': mine})
        return True
    except urllib.error.HTTPError as error:
        if error.code != 422:
            raise
    taken = found(ref.replace('refs/', 'git/ref/', 1))
    if not taken:
        return False
    left = taken['object']['sha']
    run, _, attempt = github('GET', 'git/commits/' + left)['message'].strip().partition('/')
    if (found(f'actions/runs/{run}/attempts/{attempt}') or {'status': 'completed'})['status'] != 'completed':
        return False
    swap = {'repositoryId': github('GET', '')['node_id'], 'refUpdates': [{'name': ref, 'beforeOid': left, 'afterOid': mine, 'force': True}]}
    return not github('POST', 'graphql', {'query': SWAP, 'variables': {'input': swap}}).get('errors')


def release(box):
    if (box / 'taken').exists():
        number = (box / 'taken').read_text()
        (box / 'taken').unlink()  # tried once: by a second time the tunnel could be another job's
        try:
            github('DELETE', f'git/{TAKEN}{number}')
        except OSError as error:
            print(f'::warning::A tunnel was not given back ({type(error).__name__}). It is free again when this run is over.')


def open_tunnel(box, pool, probe, detached):
    """The host of a free tunnel, once it leads here. Two that do not come up are enough to give up."""
    binary, failed = tunnel_binary(box), 0
    for number in random.sample(range(1, len(pool['slots']) + 1), len(pool['slots'])):
        if failed == 2 or not claim(number):
            continue
        (box / 'taken').write_text(str(number))
        slot = pool['slots'][number - 1]
        environment = {name: value for name, value in os.environ.items() if name in ('PATH', 'HOME')} | {'TUNNEL_TOKEN': slot['token']}
        with (box / 'tunnel.log').open('wb') as log:
            process = subprocess.Popen([str(binary), 'tunnel', '--no-autoupdate', '--protocol', 'http2', 'run'],
                                       env=environment, **{**detached, 'stdout': log, 'stderr': subprocess.STDOUT})
        (box / 'tunnel.pid').write_text(str(process.pid))
        access = {'CF-Access-Client-Id': pool['client_id'], 'CF-Access-Client-Secret': pool['client_secret']}
        began, status = time.monotonic(), None
        while process.poll() is None and time.monotonic() - began < 45:
            try:
                status = call(f'https://{slot["host"]}/{probe}', timeout=10, headers=access)[0]
            except OSError as error:
                status = type(error).__name__
            if status == 204:
                print(f'The mailbox is behind tunnel {number}.', flush=True)
                return slot['host']
            time.sleep(1)
        print(f'::warning::Tunnel {number} did not come up (last answer: {status}).', flush=True)
        process.kill()
        process.wait()
        release(box)
        failed += 1
    sys.exit('::error::No tunnel is free or working for the mailbox.')


def open_mailbox(args):
    box, probe = args.mailbox, secrets.token_hex(16)
    # {port, client_id, client_secret, slots: [{host, token}]}; the caller has hidden each part from the log.
    pool = {} if args.local else json.loads(os.environ['EPHEMERAL_HUB_TUNNELS'])
    box.mkdir(parents=True, mode=0o700)
    save(box / 'mailbox.json', {'id': '', 'probe': probe})
    detached = {'stdin': subprocess.DEVNULL, 'stdout': subprocess.DEVNULL, 'stderr': subprocess.DEVNULL, 'start_new_session': True}
    server = subprocess.Popen([sys.executable, __file__, 'serve', '--mailbox', str(box), '--port', str(pool.get('port', 0))], **detached)
    (box / 'server.pid').write_text(str(server.pid))
    port = until(20, 'Starting the mailbox', lambda: (box / 'port').exists() and (box / 'port').read_text())
    label = f'http://127.0.0.1:{port}' if args.local else open_tunnel(box, pool, probe, detached)
    save(box / 'ask.json', {'label': label, 'probe': probe, 'request': {
        'revision': args.revision, 'source_repository': args.source_repository, 'kind': args.kind, 'consumer': args.consumer}})
    ask(box)


def ask(box):
    """Publish the request, the first time or again. Answers to an earlier one no longer fit."""
    given, request_id, now = load(box / 'ask.json'), secrets.token_hex(8), int(time.time())
    for name in ('reply.json', 'live.json', 'finished', 'told'):
        (box / name).unlink(missing_ok=True)
    save(box / 'request.json', given['request'] | {'id': request_id, 'issued_at': now})
    save(box / 'mailbox.json', {'id': request_id, 'probe': given['probe']})
    pointer = seal(os.environ['EPHEMERAL_HUB_KEY'], 'pointer', {'i': request_id, 't': given['label']})
    name = f'{now}-{base64.urlsafe_b64encode(pointer).decode().rstrip("=")}'
    (box / 'ref').write_text(name)
    if os.environ.get('GH_TOKEN'):
        github('POST', 'git/refs', {'ref': REFS + name, 'sha': os.environ['GITHUB_SHA']})
    print('The request is published.', flush=True)


def running(pid):
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False


def show_live(box, shown):
    """Print the tests' new result lines. They come from untrusted code, so nothing in them may read as a command
    to GitHub: those start with :: or contain ##[."""
    lines = answer(box, 'live.json').get('lines', [])
    for line in lines[shown:]:
        line = re.sub(r'[^\x20-\x7e]', '?', str(line)[:300])
        print('  | ' + line.replace('::', ': :').replace('##[', '# #['))
    sys.stdout.flush()
    return len(lines)


def wait(args):
    """The suite does not need the internet, so silence during a run means nothing: the results come when they can.
    A run that was lost or failed is asked for once more; after that, or without an answer to a request, it is over."""
    restarts, deadline = args.restarts, time.monotonic() + args.minutes * 60
    last, asked, shown = None, time.monotonic(), 0
    while time.monotonic() < deadline and (last or time.monotonic() - asked < args.answer_minutes * 60):
        reply = answer(args.mailbox, 'reply.json')
        state = reply.get('state')
        if state != last:
            if last is None:
                withdraw(args.mailbox)
            last = state
            print(f'Hub: {state if state in STATES else "unknown state"}.', flush=True)
        shown = show_live(args.mailbox, shown)
        if state == 'failed':
            reason = re.sub(r'[^A-Za-z0-9 (),.-]', '', str(reply.get('reason')))[:200]
            if not restarts or reply.get('again') is False:
                sys.exit(f'::warning::The hub run failed: {reason}.')
            print(f'::warning::The hub run failed: {reason}. Asking for it once more.', flush=True)
            restarts -= 1
            ask(args.mailbox)
            last, asked, shown = None, time.monotonic(), 0
            deadline = max(deadline, asked + args.restart_minutes * 60)
            continue
        if state == 'done':
            args.results.mkdir(parents=True, exist_ok=True)
            for name, data in (reply.get('files') or {}).items():
                if not FILE.fullmatch(name):
                    sys.exit('::error::A result has an unexpected name.')
                (args.results / name).write_bytes(gzip.decompress(base64.b64decode(data, validate=True)))
            passed = reply.get('passed') is True
            print(f'The tests {"passed" if passed else "did not pass"}.')
            if os.environ.get('GITHUB_OUTPUT'):
                with open(os.environ['GITHUB_OUTPUT'], 'a') as output:
                    output.write(f'passed={str(passed).lower()}\n')
            return
        time.sleep(3)
        for name, what in (('server.pid', 'mailbox'), ('tunnel.pid', 'tunnel')):
            if (args.mailbox / name).exists() and not running(int((args.mailbox / name).read_text())):
                sys.exit(f"::warning::This job's own {what} ended.")
    withdraw(args.mailbox)
    sys.exit(f'::warning::No results within {args.minutes:g} minutes.' if last else '::warning::The hub host did not answer. Is it running?')


def finish(args):
    if load(args.mailbox / 'reply.json').get('state') in ('queued', 'starting', 'testing'):
        (args.mailbox / 'finished').touch()
        # A host that has been silent will not ask again soon; it ends its run once the mailbox is gone.
        silent = time.time() - (args.mailbox / 'heard').stat().st_mtime > 120
        deadline = time.monotonic() + (0 if silent else 60)
        while not (args.mailbox / 'told').exists() and time.monotonic() < deadline:
            time.sleep(1)
        time.sleep(1)
    withdraw(args.mailbox)
    for name in ('server.pid', 'tunnel.pid'):
        try:
            os.kill(int((args.mailbox / name).read_text()), signal.SIGKILL)
        except (OSError, ValueError):
            pass
    release(args.mailbox)  # last: the next job may take the tunnel at once


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('command', choices=['open', 'wait', 'finish', 'serve'])
    parser.add_argument('--mailbox', type=Path, required=True)
    parser.add_argument('--results', type=Path)
    parser.add_argument('--revision')
    parser.add_argument('--source-repository')
    parser.add_argument('--kind', default='jvm')
    parser.add_argument('--consumer', help='what will use the hub, for the logs')
    parser.add_argument('--minutes', type=float, default=60)
    parser.add_argument('--answer-minutes', type=float, default=5)
    parser.add_argument('--restarts', type=int, default=1, help='how often a run that failed or was lost is asked for again')
    parser.add_argument('--restart-minutes', type=float, default=35, help='what a restarted run gets at least')
    parser.add_argument('--port', type=int, default=0)
    parser.add_argument('--local', action='store_true', help='tests only: no tunnel')
    args = parser.parse_args()
    {'open': open_mailbox, 'wait': wait, 'finish': finish, 'serve': lambda given: serve(given.mailbox, given.port)}[args.command](args)


if __name__ == '__main__':
    main()
