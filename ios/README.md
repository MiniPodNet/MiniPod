# MiniPod for iPhone

Native SwiftUI app. Requires Xcode 26 and iOS 18 or later.

## Build

```bash
./scripts/fetch-marmotkit.sh   # once: downloads and checks MarmotKit (group chats)
open MiniPod.xcodeproj
```

Choose the `MiniPod` scheme and run. MarmotKit only ships for real devices, so group chats are
turned off in simulator builds; everything else works in the simulator.

From the command line:

```bash
xcodebuild -project MiniPod.xcodeproj -scheme MiniPod \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
```

`./scripts/run_native_sim.sh` builds and opens the app in a simulator.

## Layout

- `MiniPod/Core` - Nostr, audio, keys, encryption and services
- `MiniPod/ViewModels` - app state
- `MiniPod/Views/DesignKit` - the screens
- `project.yml` - [XcodeGen](https://github.com/yonaskolb/XcodeGen) description of the project
