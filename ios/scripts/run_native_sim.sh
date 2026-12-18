#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PROJECT_PATH="$ROOT_DIR/MiniPod.xcodeproj"
SCHEME="${SCHEME:-MiniPod}"
BUNDLE_ID="${BUNDLE_ID:-net.minipod.ios}"
SIMULATOR_ID="${SIMULATOR_ID:-booted}"
SIMULATOR_NAME="${SIMULATOR_NAME:-iPhone 16e}"
OPEN_SIMULATOR="${OPEN_SIMULATOR:-1}"

extract_udid() {
  local line="$1"
  if [[ "$line" =~ \(([A-F0-9-]+)\) ]]; then
    echo "${BASH_REMATCH[1]}"
  fi
}

find_booted_iphone_udid() {
  while IFS= read -r line; do
    [[ "$line" == *"iPhone"* ]] || continue
    [[ "$line" == *"(Booted)"* ]] || continue
    local udid
    udid="$(extract_udid "$line")"
    if [[ -n "$udid" ]]; then
      echo "$udid"
      return 0
    fi
  done < <(xcrun simctl list devices available)
  return 1
}

find_shutdown_iphone_udid() {
  local preferred_name="${1:-$SIMULATOR_NAME}"

  while IFS= read -r line; do
    [[ "$line" == *"$preferred_name"* ]] || continue
    [[ "$line" == *"(Shutdown)"* ]] || continue
    local udid
    udid="$(extract_udid "$line")"
    if [[ -n "$udid" ]]; then
      echo "$udid"
      return 0
    fi
  done < <(xcrun simctl list devices available)

  while IFS= read -r line; do
    [[ "$line" == *"iPhone"* ]] || continue
    [[ "$line" == *"(Shutdown)"* ]] || continue
    local udid
    udid="$(extract_udid "$line")"
    if [[ -n "$udid" ]]; then
      echo "$udid"
      return 0
    fi
  done < <(xcrun simctl list devices available)

  return 1
}

find_iphone_udid_by_name() {
  local target_name="$1"

  while IFS= read -r line; do
    [[ "$line" == *"$target_name"* ]] || continue
    [[ "$line" == *"iPhone"* ]] || continue
    local udid
    udid="$(extract_udid "$line")"
    if [[ -n "$udid" ]]; then
      echo "$udid"
      return 0
    fi
  done < <(xcrun simctl list devices available)

  return 1
}

destination_udid_from_string() {
  local destination="$1"
  if [[ "$destination" =~ id=([A-F0-9-]+) ]]; then
    echo "${BASH_REMATCH[1]}"
  fi
}

destination_name_from_string() {
  local destination="$1"
  if [[ "$destination" =~ name=([^,]+) ]]; then
    echo "${BASH_REMATCH[1]}"
  fi
}

resolve_simulator_udid() {
  if [[ -n "${DESTINATION:-}" ]]; then
    local explicit_udid
    explicit_udid="$(destination_udid_from_string "$DESTINATION")"
    if [[ -n "$explicit_udid" ]]; then
      echo "$explicit_udid"
      return 0
    fi

    local explicit_name
    explicit_name="$(destination_name_from_string "$DESTINATION")"
    if [[ -n "$explicit_name" ]]; then
      local named_udid
      named_udid="$(find_iphone_udid_by_name "$explicit_name" || true)"
      if [[ -n "$named_udid" ]]; then
        echo "$named_udid"
        return 0
      fi
    fi
  fi

  if [[ "$SIMULATOR_ID" != "booted" ]]; then
    echo "$SIMULATOR_ID"
    return 0
  fi

  local resolved
  resolved="$(find_booted_iphone_udid || true)"
  if [[ -n "$resolved" ]]; then
    echo "$resolved"
    return 0
  fi

  resolved="$(find_shutdown_iphone_udid "$SIMULATOR_NAME" || true)"
  if [[ -n "$resolved" ]]; then
    echo "$resolved"
    return 0
  fi

  echo "[native] ERROR: No iPhone simulator found. Create one in Xcode > Settings > Platforms." >&2
  exit 1
}

TARGET_SIMULATOR_UDID="$(resolve_simulator_udid)"

if [[ -n "${DESTINATION:-}" ]]; then
  RESOLVED_DESTINATION="$DESTINATION"
else
  RESOLVED_DESTINATION="platform=iOS Simulator,id=$TARGET_SIMULATOR_UDID"
fi

echo "[native] Building $SCHEME for $RESOLVED_DESTINATION"
xcodebuild \
  -project "$PROJECT_PATH" \
  -scheme "$SCHEME" \
  -destination "$RESOLVED_DESTINATION" \
  build >/tmp/minipod_native_build.log

echo "[native] Resolving app bundle path"
BUILD_SETTINGS="$(xcodebuild -project "$PROJECT_PATH" -scheme "$SCHEME" -destination "$RESOLVED_DESTINATION" -showBuildSettings)"
TARGET_BUILD_DIR="$(echo "$BUILD_SETTINGS" | awk -F' = ' '/TARGET_BUILD_DIR/ {print $2; exit}')"
FULL_PRODUCT_NAME="$(echo "$BUILD_SETTINGS" | awk -F' = ' '/FULL_PRODUCT_NAME/ {print $2; exit}')"
APP_PATH="$TARGET_BUILD_DIR/$FULL_PRODUCT_NAME"

echo "[native] Booting simulator $TARGET_SIMULATOR_UDID"
xcrun simctl boot "$TARGET_SIMULATOR_UDID" >/dev/null 2>&1 || true
xcrun simctl bootstatus "$TARGET_SIMULATOR_UDID" -b
if [[ "$OPEN_SIMULATOR" == "1" ]]; then
  open -a Simulator --args -CurrentDeviceUDID "$TARGET_SIMULATOR_UDID" >/dev/null 2>&1 || true
fi

echo "[native] Installing $APP_PATH"
xcrun simctl install "$TARGET_SIMULATOR_UDID" "$APP_PATH"

echo "[native] Launching $BUNDLE_ID"
xcrun simctl terminate "$TARGET_SIMULATOR_UDID" "$BUNDLE_ID" >/dev/null 2>&1 || true
xcrun simctl launch "$TARGET_SIMULATOR_UDID" "$BUNDLE_ID"

echo "[native] Done"
