# Run inside Ubuntu only. Download the complete official package, never a single CLI binary.
set -eu
version=0.172.0
case "$(uname -m)" in
  aarch64)
    target=aarch64-unknown-linux-musl
    size=201917755
    digest=faf17b8071927f33346a805dc8cb45de4e08c0d75cf0e5e68cecddca28b8861e
    ;;
  x86_64)
    target=x86_64-unknown-linux-musl
    size=200434347
    digest=63e3b00065ed7f62166d0522e17f663cb866a31d80d03e63365482ed34a1d991
    ;;
  *) printf 'Codex requires ARM64 or x86_64 Ubuntu.\n' >&2; exit 1 ;;
esac

# Refuse redirected managed paths; preserve all Codex authentication and configuration files.
safe_directory() {
  test ! -L "$1" || { printf 'Refusing symlink directory: %s\n' "$1" >&2; exit 1; }
  if [ -e "$1" ]; then test -d "$1"; else mkdir -m 700 -- "$1"; fi
}
for directory in "$HOME/.codex" "$HOME/.codex/packages" "$HOME/.codex/packages/standalone" \
    "$HOME/.codex/packages/standalone/releases" "$HOME/.local" "$HOME/.local/bin" \
    "$HOME/.cache" "$HOME/.cache/zakocoder" "$HOME/.cache/zakocoder/codex"; do
  safe_directory "$directory"
done
base="$HOME/.codex/packages/standalone"
cache="$HOME/.cache/zakocoder/codex"
release="$base/releases/$version-$target"
test ! -L "$base/.zakocoder-install.lock"
if [ -e "$base/.zakocoder-install.lock" ]; then test -f "$base/.zakocoder-install.lock"; fi
exec 9>"$base/.zakocoder-install.lock"
flock -n 9 || { printf 'Codex installation is already running.\n' >&2; exit 1; }

validate() {
  test ! -L "$1" && test -s "$1/codex-package.json" &&
  test -x "$1/bin/codex" && test -x "$1/bin/codex-code-mode-host" &&
  test -x "$1/bin/codex-exec-server" && test -x "$1/codex-path/rg" &&
  test -x "$1/codex-resources/bwrap" &&
  test "$("$1/bin/codex" --version)" = "codex-cli $version"
}

# Unknown directories are never replaced, even when they resemble an incomplete install.
if [ -e "$release" ] || [ -L "$release" ]; then
  if ! validate "$release"; then
    printf 'Existing Codex release is incomplete; preserved at %s. Move it aside before retrying.\n' "$release" >&2
    exit 1
  fi
else
  available=$(df -Pk "$base" | awk 'END {print $4}')
  case "$available" in ''|*[!0-9]*) exit 1 ;; esac
  [ "$available" -ge 1048576 ] || { printf 'Codex installation requires at least 1 GiB free.\n' >&2; exit 1; }
  archive="$cache/codex-package-$version-$target.tar.gz"
  partial="$archive.partial"
  test ! -L "$archive" && test ! -L "$partial"
  if [ -e "$archive" ]; then
    test -f "$archive"
    if ! printf '%s  %s\n' "$digest" "$archive" | sha256sum --status -c -; then rm -f -- "$archive"; fi
  fi
  if [ ! -f "$archive" ]; then
    if [ -e "$partial" ]; then test -f "$partial"; fi
    url="https://github.com/openai/codex/releases/download/rust-v$version/codex-package-$target.tar.gz"
    downloaded=false
    for attempt in 1 2 3 4 5; do
      have=$(stat -c %s "$partial" 2>/dev/null || printf '0')
      if [ "$have" -eq "$size" ]; then downloaded=true; break; fi
      if [ "$have" -gt "$size" ]; then rm -f -- "$partial"; fi
      # Each retry recomputes the range from the actual partial file; cancellation keeps it.
      if curl --fail --location --proto '=https' --proto-redir '=https' --connect-timeout 30 \
          --max-time 300 --max-filesize "$size" --continue-at - -o "$partial" "$url"; then
        downloaded=true
        break
      fi
    done
    "$downloaded" || { printf 'Codex download interrupted; retry to resume.\n' >&2; exit 1; }
    if [ "$(stat -c %s "$partial")" -ne "$size" ] ||
        ! printf '%s  %s\n' "$digest" "$partial" | sha256sum --status -c -; then
      rm -f -- "$partial"
      printf 'Codex package size or SHA-256 mismatch; installation stopped.\n' >&2
      exit 1
    fi
    mv -- "$partial" "$archive"
  fi
  printf '%s  %s\n' "$digest" "$archive" | sha256sum -c -
  staging=$(mktemp -d "$base/releases/.zakocoder-install.XXXXXX")
  # Only remove the unique directory created by this invocation, never a pre-existing path.
  trap 'rm -rf -- "$staging"' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  tar --extract --gzip --file "$archive" --directory "$staging" --no-same-owner --no-same-permissions
  validate "$staging"
  # No fixed release directory is ever removed or overwritten to repair an installation.
  mv -T -- "$staging" "$release"
  trap - EXIT INT TERM
fi

# Preserve previous launchers as uniquely named backups. Never remove user executables or
# non-link directories. Atomic link replacement also keeps an existing current link usable.
for launcher in "$base/current" "$HOME/.local/bin/codex" "$HOME/.local/bin/codex-code-mode-host"; do
  if [ -e "$launcher" ] || [ -L "$launcher" ]; then
    test -L "$launcher" || test -f "$launcher" || { printf 'Refusing launcher directory: %s\n' "$launcher" >&2; exit 1; }
  fi
done
link_launcher() {
  destination=$1
  source=$2
  if [ -L "$destination" ] && [ "$(readlink "$destination")" = "$source" ]; then return; fi
  if [ -e "$destination" ] || [ -L "$destination" ]; then
    backup=$(mktemp "$destination.before-zakocoder.XXXXXX")
    # Copy a symlink as a symlink, rather than reading its possibly private target.
    cp -P --preserve=mode -- "$destination" "$backup"
    printf 'Preserved previous launcher: %s\n' "$backup"
  fi
  temporary_link=$(mktemp -u "$destination.zakocoder-link.XXXXXX")
  ln -s -- "$source" "$temporary_link"
  mv -Tf -- "$temporary_link" "$destination"
}
link_launcher "$base/current" "$release"
link_launcher "$HOME/.local/bin/codex" "$base/current/bin/codex"
link_launcher "$HOME/.local/bin/codex-code-mode-host" "$base/current/bin/codex-code-mode-host"
"$HOME/.local/bin/codex" --version
printf 'Codex installed. Open a new Ubuntu terminal, run codex login or configure Codex there, then run codex.\n'
