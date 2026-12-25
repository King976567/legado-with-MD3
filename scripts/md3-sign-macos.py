#!/usr/bin/env python3
"""Run the existing local MD3 signer without putting its password in args or logs."""

import argparse
import errno
import os
from pathlib import Path
import pty
import select
import signal
import stat
import sys
import termios
import time


PROMPT = b'MD3 signing code (hidden input): '


def load_password(path):
    # Open only after the real signer reaches its hidden prompt. Refuse links,
    # pipes, shared permissions and ambiguous multi-line input.
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_NOCTTY
    with os.fdopen(os.open(path, flags), 'rb') as source:
        metadata = os.fstat(source.fileno())
        if (not stat.S_ISREG(metadata.st_mode) or metadata.st_uid != os.getuid()
                or stat.S_IMODE(metadata.st_mode) != 0o600):
            raise ValueError('The configured password file must be a private regular file owned by this user (chmod 600).')
        data = source.read(4097)
    password = data.removesuffix(b'\r\n') if data.endswith(b'\r\n') else data.removesuffix(b'\n')
    if len(data) > 4096 or not password.strip() or any(c < 32 or c == 127 for c in password):
        raise ValueError('The configured password file must contain exactly one nonempty signing password line.')
    return password


def sign(signer, apk, output, previous, password_file, timeout=180):
    pid, fd = pty.fork()
    if pid == 0:
        try:
            os.environ.pop('MD3_USE_KEYCHAIN', None)
            os.environ.pop('MD3_RELEASE_KEYSTORE_PASSWORD', None)
            os.execv('/bin/bash', ['/bin/bash', str(signer), str(apk), str(output), str(previous)])
        finally:
            os._exit(127)

    deadline = time.monotonic() + timeout
    sent = reaped = False
    tail = b''
    try:
        while True:
            left = deadline - time.monotonic()
            if left <= 0 or not select.select([fd], [], [], left)[0]:
                raise TimeoutError('Signing timed out; no APK is accepted by this wrapper.')
            try:
                chunk = os.read(fd, 4096)
            except OSError as err:
                if err.errno != errno.EIO:  # Some PTYs report EIO on EOF.
                    raise
                break
            if not chunk:
                break
            # Never forward the child's terminal output (including on errors).
            if not sent:
                tail += chunk
                if PROMPT in tail:
                    password = load_password(password_file)
                    attrs = termios.tcgetattr(fd)
                    attrs[3] &= ~(termios.ECHO | termios.ECHONL)
                    termios.tcsetattr(fd, termios.TCSANOW, attrs)
                    try:
                        remaining = memoryview(password + b'\n')
                        while remaining:
                            remaining = remaining[os.write(fd, remaining):]
                    finally:
                        del password
                    sent = True
                tail = tail[-(len(PROMPT) - 1):]

        while True:
            ended, status = os.waitpid(pid, os.WNOHANG)
            if ended:
                reaped = True
                break
            if time.monotonic() >= deadline:
                raise TimeoutError('Signing timed out; no APK is accepted by this wrapper.')
            time.sleep(0.02)
        if not sent:
            raise ValueError('The signer exited before its expected hidden prompt. Check the signer, build tools, and unsigned APK.')
        if status != 0 or not output.is_file() or output.is_symlink():
            raise ValueError('The signer did not publish a verified APK. Check the configured signing input and signer.')
    finally:
        os.close(fd)
        if not reaped:
            try:
                os.killpg(pid, signal.SIGKILL)
            except ProcessLookupError:
                try:
                    os.kill(pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            os.waitpid(pid, 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--signer', type=Path, required=True)
    parser.add_argument('--password-file', type=Path, required=True, help='Path only; never pass the password itself.')
    parser.add_argument('unsigned', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('previous_version_code', type=int)
    args = parser.parse_args()
    if args.output.exists() or args.output.is_symlink():
        parser.exit(1, 'Output already exists. Verify it before resuming; do not overwrite it.\n')
    try:
        sign(args.signer, args.unsigned, args.output, args.previous_version_code, args.password_file)
    except (ValueError, TimeoutError) as err:
        parser.exit(1, f'{err}\n')
    except OSError:
        parser.exit(1, 'Cannot access the configured input or the signer terminal. No APK was accepted by this wrapper.\n')
    print('Local signer completed. Verify the signed APK and run the upgrade acceptance gate before delivery.')


if __name__ == '__main__':
    main()
