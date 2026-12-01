#!/usr/bin/env python3
"""Unified cross-platform build CLI for Unciv (Windows + Linux)."""

from collections import deque
from dataclasses import dataclass
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
from typing import Sequence


@dataclass(frozen=True)
class CommandSpec:
    name: str
    summary: str
    gradle_args: tuple[str, ...]
    interactive: bool = False
    check_android: bool = False


COMMANDS: tuple[CommandSpec, ...] = (
    CommandSpec('run', 'Launch desktop game (--debug for JDWP)', (':desktop:run',), interactive=True),
    CommandSpec('ui', 'Launch FasterUIDevelopment UI sandbox', (':tests:fasterUiDev',), interactive=True),
    CommandSpec(
        'compile',
        'Fast compile check (core, desktop, tests)',
        (':core:compileKotlin', ':desktop:compileKotlin', ':tests:compileTestKotlin'),
    ),
    CommandSpec('test', 'Run unit tests (optional filter: dev test CityTest)', (':tests:test',)),
    CommandSpec('lint', 'Run Detekt static analysis', ('detekt',)),
    CommandSpec(
        'check',
        'Run compile + unit tests + Detekt',
        (':core:compileKotlin', ':desktop:compileKotlin', ':tests:compileTestKotlin', ':tests:test', 'detekt'),
    ),
    CommandSpec('dist', 'Build fat JAR or Packr bundle (--target jar|windows|linux)', (':desktop:dist',)),
    CommandSpec('web', 'Build TeaVM web bundle (-Pweb)', ('-Pweb', ':web:preparePages')),
    CommandSpec('android', 'Build Android APK (--release for release build)', (':android:assembleDebug',), check_android=True),
    CommandSpec('clean', 'Clean Gradle build outputs', ('clean',)),
    CommandSpec('doctor', 'Check local toolchain (Python, JDK 25, Gradle, Android SDK)', ()),
    CommandSpec('gradle', 'Raw Gradle wrapper passthrough', (), interactive=True),
)


def windows_command(args: Sequence[str]) -> str:
    quoted_args = []
    for arg in args:
        if any(char in arg for char in '"%\r\n\0'):
            raise ValueError('Windows Gradle arguments cannot contain quotes, percent signs, or line breaks')
        # Keep cmd metacharacters inside quotes and preserve trailing backslashes
        # when the batch wrapper forwards the argument to Java.
        trailing_backslashes = len(arg) - len(arg.rstrip('\\'))
        quoted_args.append('"' + arg + '\\' * trailing_backslashes + '"')

    # /s removes the outer quotes. Pass a string so subprocess does not apply
    # C runtime quoting to the command that cmd.exe needs to parse itself.
    command = ' '.join([r'.\gradlew.bat', *quoted_args])
    return f'cmd.exe /d /v:off /s /c "{command}"'


def format_gradle_display(args: Sequence[str]) -> str:
    wrapper = r'.\gradlew.bat' if os.name == 'nt' else './gradlew'
    return ' '.join([wrapper, *args])


def get_android_sdk_path(repo: Path) -> str | None:
    local_properties = repo / 'local.properties'
    if local_properties.is_file():
        try:
            for raw_line in local_properties.read_text(encoding='utf-8').splitlines():
                line = raw_line.strip()
                if not line or line.startswith('#') or '=' not in line:
                    continue
                key, value = line.split('=', 1)
                if key.strip() == 'sdk.dir' and value.strip():
                    return value.strip()
        except OSError:
            pass
    return os.environ.get('ANDROID_HOME') or None


def detect_java_version() -> tuple[str | None, bool]:
    java_bin = shutil.which('java')
    if not java_bin:
        return None, False
    try:
        result = subprocess.run(
            [java_bin, '-version'],
            capture_output=True,
            text=True,
            check=False,
        )
    except OSError:
        return None, False
    output = (result.stderr or result.stdout or '').strip()
    first_line = output.splitlines()[0] if output else ''
    is_25 = '"25.' in first_line or '"25"' in first_line or ' 25.' in first_line
    return first_line or None, is_25


def run_preflight_warnings(repo: Path, check_android: bool, quiet: bool) -> None:
    if quiet:
        return
    wrapper = repo / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
    if not wrapper.is_file():
        print(f'[warn] Gradle wrapper not found at {wrapper}', file=sys.stderr)
    if check_android and get_android_sdk_path(repo) is None:
        print(
            '[warn] Neither ANDROID_HOME nor local.properties (sdk.dir) is set; '
            'Gradle may skip or fail the :android project.',
            file=sys.stderr,
        )


def run_doctor(repo: Path) -> int:
    print('Unciv Environment Doctor')
    print('------------------------')
    py_ver = f'{sys.version_info.major}.{sys.version_info.minor}.{sys.version_info.micro}'
    print(f'[ok]   Python:  {py_ver} ({sys.executable})')

    java_line, is_25 = detect_java_version()
    if java_line is None:
        print('[warn] Java:    not found on PATH (Gradle foojay may auto-provision JDK 25)')
    elif is_25:
        print(f'[ok]   Java:    {java_line}')
    else:
        print(f'[warn] Java:    {java_line} (project targets JDK 25; Gradle foojay may auto-provision)')

    wrapper_name = 'gradlew.bat' if os.name == 'nt' else 'gradlew'
    wrapper_path = repo / wrapper_name
    if wrapper_path.is_file():
        print(f'[ok]   Gradle:  {wrapper_name} present')
    else:
        print(f'[fail] Gradle:  {wrapper_name} missing in {repo}')

    android_sdk = get_android_sdk_path(repo)
    if android_sdk:
        print(f'[ok]   Android: {android_sdk}')
    else:
        print('[info] Android: not configured (optional; set ANDROID_HOME or local.properties)')
    return 0


def should_show_filtered_line(line: str, in_failure_block: bool) -> tuple[bool, bool]:
    stripped = line.strip()
    if not stripped:
        return False, in_failure_block

    if stripped.startswith('FAILURE:') or stripped.startswith('* What went wrong:') or stripped.startswith('* Try:'):
        return True, True
    if stripped.startswith('BUILD SUCCESSFUL') or stripped.startswith('BUILD FAILED'):
        return True, False
    if stripped.startswith('> Task :'):
        return True, False

    if in_failure_block:
        return True, True

    lowered = stripped.lower()
    if (
        stripped.startswith('e: ')
        or stripped.startswith('w: ')
        or stripped.startswith('error:')
        or 'FAILED' in stripped
        or 'Exception' in stripped
        or 'Error:' in stripped
        or 'AssertionError' in stripped
        or 'detekt' in lowered and ('issue' in lowered or 'violation' in lowered or 'weighted' in lowered)
    ):
        return True, False

    return False, False


def run_gradle(
    repo: Path,
    gradle_args: Sequence[str],
    *,
    interactive: bool,
    dry_run: bool,
    verbose: bool,
    quiet: bool,
) -> int:
    final_args = list(gradle_args)
    use_filtered = not interactive and not verbose

    if use_filtered and not any(arg.startswith('--console') for arg in final_args):
        final_args.insert(0, '--console=plain')

    if not quiet:
        print(f'[dev] -> {format_gradle_display(final_args)}')

    if dry_run:
        return 0

    start = time.monotonic()
    try:
        if not use_filtered:
            if os.name == 'nt':
                returncode = subprocess.run(windows_command(final_args), cwd=repo).returncode
            else:
                returncode = subprocess.run(['./gradlew', *final_args], cwd=repo).returncode
            code = 128 - returncode if returncode < 0 else returncode
            if not quiet and not interactive:
                elapsed = time.monotonic() - start
                status = 'PASS' if code == 0 else f'FAIL (exit {code})'
                print(f'[dev] {status} ({elapsed:.1f}s)')
            return code

        if os.name == 'nt':
            proc = subprocess.Popen(
                windows_command(final_args),
                cwd=repo,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding='utf-8',
                errors='replace',
            )
        else:
            proc = subprocess.Popen(
                ['./gradlew', *final_args],
                cwd=repo,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding='utf-8',
                errors='replace',
            )

        tail: deque[str] = deque(maxlen=60)
        in_failure_block = False
        assert proc.stdout is not None
        for raw_line in proc.stdout:
            line = raw_line.rstrip('\r\n')
            tail.append(line)
            show, in_failure_block = should_show_filtered_line(line, in_failure_block)
            if show:
                print(line, flush=True)

        returncode = proc.wait()
        code = 128 - returncode if returncode < 0 else returncode
        elapsed = time.monotonic() - start

        if code != 0:
            print('\n[dev] Build failed — last 60 lines of raw Gradle output:', file=sys.stderr)
            for buffered in tail:
                print(buffered, file=sys.stderr)

        if not quiet:
            status = 'PASS' if code == 0 else f'FAIL (exit {code})'
            print(f'[dev] {status} ({elapsed:.1f}s)')
        return code
    except (OSError, ValueError) as error:
        print(f'build.py: {error}', file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130


def print_cheat_sheet() -> None:
    prefix = 'dev' if os.name == 'nt' else './dev'
    print('Unciv Unified Build CLI')
    print(f'Usage: {prefix} [global flags] <command> [options] [-- <extra gradle args>]')
    print('')
    print('Commands:')
    for spec in COMMANDS:
        print(f'  {spec.name:<10} {spec.summary}')
    print('')
    print('Global flags:')
    print('  -n, --dry-run    Print exact Gradle command without running it')
    print('  -v, --verbose    Stream full raw Gradle output (disable log filter)')
    print('  -q, --quiet      Suppress [dev] header and timing footer')
    print('  --no-purity      Pass -Ppurity=false for faster local iteration')
    print('')
    print('Examples:')
    print(f'  {prefix} run')
    print(f'  {prefix} test CityTest')
    print(f'  {prefix} check --no-purity')
    print(f'  {prefix} dist --target linux')


def run_interactive_menu(repo: Path) -> int:
    print('Unciv Build Menu')
    print('----------------')
    menu_items = [spec for spec in COMMANDS if spec.name != 'gradle']
    for idx, spec in enumerate(menu_items, start=1):
        print(f'  {idx:>2}. {spec.name:<10} {spec.summary}')
    print('   0. exit')
    print('')
    try:
        choice = input('Select an option [0-11]: ').strip()
    except (EOFError, KeyboardInterrupt):
        print('')
        return 0

    if not choice or choice == '0':
        return 0

    if not choice.isdigit():
        print(f'Invalid selection: {choice}', file=sys.stderr)
        return 1

    index = int(choice)
    if index < 1 or index > len(menu_items):
        print(f'Selection out of range: {choice}', file=sys.stderr)
        return 1

    selected = menu_items[index - 1]
    if selected.name == 'test':
        try:
            test_filter = input('Optional test filter (leave blank for all tests): ').strip()
        except (EOFError, KeyboardInterrupt):
            print('')
            return 0
        args = ['test', test_filter] if test_filter else ['test']
        return main(args)

    return main([selected.name])


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog='dev',
        description='Unified cross-platform build CLI for Unciv (Windows + Linux).',
    )
    parser.add_argument('-n', '--dry-run', action='store_true', help='Print Gradle command without executing it')
    parser.add_argument('-v', '--verbose', action='store_true', help='Show full raw Gradle output')
    parser.add_argument('-q', '--quiet', action='store_true', help='Suppress [dev] banner and timing footer')
    parser.add_argument('--no-purity', action='store_true', help='Pass -Ppurity=false to Gradle')

    subparsers = parser.add_subparsers(dest='command')

    run_p = subparsers.add_parser('run', help='Launch desktop game')
    run_p.add_argument('--debug', action='store_true', help='Launch with JDWP debug enabled')

    subparsers.add_parser('ui', help='Launch FasterUIDevelopment UI sandbox')
    subparsers.add_parser('compile', help='Fast compile check (core, desktop, tests)')

    test_p = subparsers.add_parser('test', help='Run unit tests')
    test_p.add_argument('filter', nargs='?', help='Optional test class or pattern (e.g. CityTest)')

    subparsers.add_parser('lint', help='Run Detekt static analysis')
    subparsers.add_parser('check', help='Run compile + unit tests + Detekt')

    dist_p = subparsers.add_parser('dist', help='Build fat JAR or Packr bundle')
    dist_p.add_argument('--target', choices=('jar', 'windows', 'linux'), default='jar', help='Distribution target')

    subparsers.add_parser('web', help='Build TeaVM web bundle (-Pweb)')

    android_p = subparsers.add_parser('android', help='Build Android APK')
    android_p.add_argument('--release', action='store_true', help='Build release APK instead of debug')

    subparsers.add_parser('clean', help='Clean Gradle build outputs')
    subparsers.add_parser('doctor', help='Check local toolchain environment')
    subparsers.add_parser('gradle', help='Raw Gradle wrapper passthrough')

    return parser


def split_extra_args(args: Sequence[str]) -> tuple[list[str], list[str]]:
    if '--' in args:
        idx = list(args).index('--')
        return list(args[:idx]), list(args[idx + 1 :])
    return list(args), []


def is_raw_gradle_passthrough(args: Sequence[str]) -> bool:
    if not args:
        return False
    first = args[0]
    if first.startswith(':'):
        return True
    known_globals = {'-n', '--dry-run', '-v', '--verbose', '-q', '--quiet', '--no-purity', '-h', '--help'}
    if first.startswith('-') and first not in known_globals:
        return True
    return False


def main(raw_args: Sequence[str]) -> int:
    repo = Path(__file__).resolve().parent

    if not raw_args:
        if sys.stdin.isatty() and sys.stdout.isatty():
            return run_interactive_menu(repo)
        print_cheat_sheet()
        return 0

    # Backward-compatible raw Gradle passthrough (e.g. `python3 build.py :tests:test`)
    if is_raw_gradle_passthrough(raw_args):
        return run_gradle(repo, raw_args, interactive=True, dry_run=False, verbose=True, quiet=True)

    # Explicit `dev gradle <args...>` passthrough before argparse consumes Gradle flags
    if raw_args[0] == 'gradle':
        return run_gradle(repo, raw_args[1:], interactive=True, dry_run=False, verbose=True, quiet=False)

    cli_args, extra_gradle_args = split_extra_args(raw_args)

    # Allow `dev --dry-run gradle <args...>` by checking for `gradle` after global flags
    known_globals = {'-n', '--dry-run', '-v', '--verbose', '-q', '--quiet', '--no-purity'}
    idx = 0
    while idx < len(cli_args) and cli_args[idx] in known_globals:
        idx += 1
    if idx < len(cli_args) and cli_args[idx] == 'gradle':
        global_flags = cli_args[:idx]
        passthrough_args = cli_args[idx + 1 :] + extra_gradle_args
        return run_gradle(
            repo,
            passthrough_args,
            interactive=True,
            dry_run=('-n' in global_flags or '--dry-run' in global_flags),
            verbose=True,
            quiet=('-q' in global_flags or '--quiet' in global_flags),
        )
    if idx < len(cli_args) and cli_args[idx].startswith(':'):
        global_flags = cli_args[:idx]
        passthrough_args = cli_args[idx:] + extra_gradle_args
        return run_gradle(
            repo,
            passthrough_args,
            interactive=True,
            dry_run=('-n' in global_flags or '--dry-run' in global_flags),
            verbose=True,
            quiet=('-q' in global_flags or '--quiet' in global_flags),
        )

    parser = build_parser()
    parsed = parser.parse_args(cli_args)

    if not parsed.command:
        print_cheat_sheet()
        return 0

    if parsed.command == 'doctor':
        return run_doctor(repo)

    gradle_args: list[str] = []
    interactive = False
    check_android = False

    if parsed.command == 'run':
        gradle_args = [':desktop:debug' if parsed.debug else ':desktop:run']
        interactive = True
    elif parsed.command == 'ui':
        gradle_args = [':tests:fasterUiDev']
        interactive = True
    elif parsed.command == 'compile':
        gradle_args = [':core:compileKotlin', ':desktop:compileKotlin', ':tests:compileTestKotlin']
    elif parsed.command == 'test':
        gradle_args = [':tests:test']
        if parsed.filter:
            pattern = parsed.filter if ('.' in parsed.filter or '*' in parsed.filter) else f'*{parsed.filter}*'
            gradle_args.extend(['--tests', pattern])
    elif parsed.command == 'lint':
        gradle_args = ['detekt']
    elif parsed.command == 'check':
        gradle_args = [
            ':core:compileKotlin',
            ':desktop:compileKotlin',
            ':tests:compileTestKotlin',
            ':tests:test',
            'detekt',
        ]
    elif parsed.command == 'dist':
        if parsed.target == 'jar':
            gradle_args = [':desktop:dist']
        elif parsed.target == 'windows':
            gradle_args = [':desktop:dist', ':desktop:packrWindows64']
        else:
            gradle_args = [':desktop:dist', ':desktop:packrLinux64']
    elif parsed.command == 'web':
        gradle_args = ['-Pweb', ':web:preparePages']
    elif parsed.command == 'android':
        gradle_args = [':android:assembleRelease' if parsed.release else ':android:assembleDebug']
        check_android = True
    elif parsed.command == 'clean':
        gradle_args = ['clean']

    if parsed.no_purity:
        gradle_args.append('-Ppurity=false')

    if extra_gradle_args:
        gradle_args.extend(extra_gradle_args)

    run_preflight_warnings(repo, check_android=check_android, quiet=parsed.quiet)
    return run_gradle(
        repo,
        gradle_args,
        interactive=interactive,
        dry_run=parsed.dry_run,
        verbose=parsed.verbose,
        quiet=parsed.quiet,
    )


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
