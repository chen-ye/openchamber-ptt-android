#!/usr/bin/env bash
set -euo pipefail
umask 077

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
OP_ACCOUNT="${OP_ACCOUNT:-my.1password.com}"

tmp_dir="$(mktemp -d)"
cleanup() {
  rm -rf -- "$tmp_dir"
}
trap cleanup EXIT INT TERM

use_op_signing=false
op_account_args=()
if [[ -f "$REPO_ROOT/signing.env.op" ]] && command -v op >/dev/null 2>&1; then
  op_signed_in=false
  if [[ -n "${OP_SERVICE_ACCOUNT_TOKEN:-}" ]] && op whoami >/dev/null 2>&1; then
    op_signed_in=true
  elif op account get --account "$OP_ACCOUNT" >/dev/null 2>&1 && op whoami --account "$OP_ACCOUNT" >/dev/null 2>&1; then
    op_account_args=(--account "$OP_ACCOUNT")
    op_signed_in=true
  fi

  if [[ "$op_signed_in" == true ]]; then
    if op read ${op_account_args[@]+"${op_account_args[@]}"} --force --out-file "$tmp_dir/release.jks" \
      "op://Android Signing/openchamber-ptt Android Keystore/Keystore/openchamber-ptt-release.jks" >/dev/null 2>&1; then
      chmod 600 "$tmp_dir/release.jks"
      export OPENCHAMBER_KEYSTORE_PATH="$tmp_dir/release.jks"
      use_op_signing=true
    else
      rm -f -- "$tmp_dir/release.jks"
    fi
  fi
fi

if [[ "$use_op_signing" == false ]]; then
  echo "Warning: 1Password CLI ('op') unavailable or not signed in for '$OP_ACCOUNT'; falling back to standard debug / unsigned release build." >&2
fi

if [[ -z "${ANDROID_HOME:-}" ]]; then
  if [[ -d "$HOME/Android/Sdk" ]]; then
    export ANDROID_HOME="$HOME/Android/Sdk"
  elif [[ -d "$HOME/Library/Android/sdk" ]]; then
    export ANDROID_HOME="$HOME/Library/Android/sdk"
  fi
fi

gradle_args=()
has_java_home_arg=false
has_version_code_arg=false
for arg in "$@"; do
  if [[ "$arg" == -Dorg.gradle.java.home=* || "$arg" == "-Dorg.gradle.java.home" ]]; then
    has_java_home_arg=true
  fi
  if [[ "$arg" == -PversionCode=* || "$arg" == "-PversionCode" ]]; then
    has_version_code_arg=true
  fi
done

if [[ -z "${OPENCHAMBER_VERSION_CODE:-}" && "$has_version_code_arg" == false ]]; then
  version_code=1
  version_name=""

  if short_sha="$(git -C "$REPO_ROOT" rev-parse --short HEAD 2>/dev/null)"; then
    base_tag="$(git -C "$REPO_ROOT" tag --merged HEAD --sort=-v:refname 2>/dev/null | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | head -n 1 || true)"
    if [[ -n "$base_tag" ]]; then
      base_ver="${base_tag#v}"
      commits_since="$(git -C "$REPO_ROOT" rev-list --count "${base_tag}..HEAD" 2>/dev/null || echo 0)"
    else
      base_ver="0.0.0"
      commits_since="$(git -C "$REPO_ROOT" rev-list --count HEAD 2>/dev/null || echo 0)"
    fi
    version_name="${base_ver}-dev.${commits_since}+${short_sha}-local"

    if [[ "$base_ver" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
      major="${BASH_REMATCH[1]}"
      minor="${BASH_REMATCH[2]}"
      patch="${BASH_REMATCH[3]}"
      offset=$(( 10#$commits_since > 999 ? 999 : 10#$commits_since ))
      version_code=$(( 10#$major * 10000000 + 10#$minor * 100000 + 10#$patch * 1000 + offset ))
      if (( version_code <= 0 )); then
        version_code=1
      fi
    fi
  fi

  adb_bin="$(command -v adb || true)"
  if [[ -z "$adb_bin" && -n "${ANDROID_HOME:-}" && -x "$ANDROID_HOME/platform-tools/adb" ]]; then
    adb_bin="$ANDROID_HOME/platform-tools/adb"
  fi
  if [[ -n "$adb_bin" ]]; then
    dumpsys_output=""
    if [[ -n "${ANDROID_SERIAL:-}" ]]; then
      dumpsys_output="$("$adb_bin" -s "$ANDROID_SERIAL" shell dumpsys package com.openchamber.ptt 2>/dev/null || true)"
    elif [[ "$("$adb_bin" get-state 2>/dev/null || true)" == "device" ]]; then
      dumpsys_output="$("$adb_bin" shell dumpsys package com.openchamber.ptt 2>/dev/null || true)"
    fi

    if [[ -n "$dumpsys_output" ]]; then
      installed_version_code=""
      while IFS= read -r line; do
        if [[ "$line" =~ versionCode=([0-9]+) ]]; then
          installed_version_code="${BASH_REMATCH[1]}"
          break
        fi
      done <<< "$dumpsys_output"

      if [[ -n "$installed_version_code" ]] && (( 10#$installed_version_code > 10#$version_code )); then
        version_code="$installed_version_code"
      fi
    fi
  fi

  export OPENCHAMBER_VERSION_CODE="$version_code"
  if [[ -z "${OPENCHAMBER_VERSION_NAME:-}" && -n "$version_name" ]]; then
    export OPENCHAMBER_VERSION_NAME="$version_name"
  fi
fi

has_configured_gradle_java_home=false
configured_gradle_java_home=""
for props_file in "$REPO_ROOT/gradle.properties" "$HOME/.gradle/gradle.properties"; do
  if [[ -f "$props_file" ]] && grep -Eq '^[[:space:]]*org\.gradle\.java\.home[[:space:]]*=' "$props_file"; then
    has_configured_gradle_java_home=true
    configured_gradle_java_home="$(grep -E '^[[:space:]]*org\.gradle\.java\.home[[:space:]]*=' "$props_file" | tail -n 1 | cut -d= -f2- | tr -d '[:space:]')"
    break
  fi
done

java_21_home=""
if [[ "$has_java_home_arg" == false ]]; then
  if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]] && "${JAVA_HOME}/bin/java" -version 2>&1 | grep -qE '"21\.'; then
    java_21_home="$JAVA_HOME"
  elif [[ -n "$configured_gradle_java_home" && -x "$configured_gradle_java_home/bin/java" ]]; then
    java_21_home="$configured_gradle_java_home"
  elif command -v mise >/dev/null 2>&1; then
    mise_java_21="$(mise where java@21 2>/dev/null || true)"
    if [[ -n "$mise_java_21" && -x "$mise_java_21/bin/java" ]]; then
      java_21_home="$mise_java_21"
    fi
  fi
  if [[ -z "$java_21_home" && -x "$HOME/.local/share/mise/installs/java/21/bin/java" ]]; then
    java_21_home="$HOME/.local/share/mise/installs/java/21"
  fi
  if [[ -z "$java_21_home" && -x "/home/linuxbrew/.linuxbrew/opt/openjdk@21/bin/java" ]]; then
    java_21_home="/home/linuxbrew/.linuxbrew/opt/openjdk@21"
  fi
  if [[ -z "$java_21_home" && -x "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java" ]]; then
    java_21_home="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
  fi
  if [[ -z "$java_21_home" && -x "/usr/libexec/java_home" ]]; then
    system_java_21="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
    if [[ -n "$system_java_21" && -x "$system_java_21/bin/java" ]]; then
      java_21_home="$system_java_21"
    fi
  fi
  if [[ -n "$java_21_home" ]]; then
    export JAVA_HOME="$java_21_home"
    if [[ "$(uname -s)" == "Darwin" || "$has_configured_gradle_java_home" == false ]]; then
      gradle_args+=("-Dorg.gradle.java.home=$java_21_home")
    fi
  fi
fi

if [[ "$#" -eq 0 ]]; then
  gradle_args+=("installDebug")
else
  gradle_args+=("$@")
fi

cd "$REPO_ROOT"
if [[ "$use_op_signing" == true ]]; then
  op run ${op_account_args[@]+"${op_account_args[@]}"} --env-file="$REPO_ROOT/signing.env.op" -- \
    ./gradlew "${gradle_args[@]}" --console=plain
else
  ./gradlew "${gradle_args[@]}" --console=plain
fi
