# Orbis Coder for Android

On-device Orbis Coder: llama.cpp compiled into the app, arm64, no server.

The app ships no model. On first launch it downloads one GGUF once, then runs offline:

- **Orbis Coder 1.5B** - 986 MB, `owel-ai/orbis-coder-1.5b-GGUF` Q4_K_M (our fine-tune of Qwen2.5-Coder-1.5B)
- **Orbis Light 0.5B** - 379 MB, stock Qwen2.5-Coder-0.5B-Instruct Q4_K_M, for phones with less RAM

## How it is built

`.github/workflows/build.yml` builds a debug-signed APK on a free GitHub Actions runner:

1. clones llama.cpp at a pinned commit
2. copies `examples/llama.android` to `examples/orbis.android`
3. overlays the files in `overlay/` (our activity, layout, manifest, gradle settings)
4. runs `./gradlew :app:assembleDebug`
5. attaches the APK to a release

No paid services, no Play Store, no card.

## Install

Download the APK from the latest release, allow "install unknown apps" for your browser or file manager, open it.

Base models are Apache-2.0 (Qwen2.5-Coder by Alibaba Cloud). llama.cpp is MIT.

## Signing

Builds are signed with the project keystore, which is stored only as the repository secrets
`ORBIS_KEYSTORE_B64` and `ORBIS_KEYSTORE_PASS`. The workflow refuses to build if either is missing,
so it cannot quietly publish an APK signed with a throwaway key.

Losing that secret means a new signing identity, and Android will not install an APK signed with a
new key over an installed one: every existing user has to uninstall once before installing again.
That is the cost accepted by keeping the keystore in exactly one place, the repo secret, with no copy
anywhere else.
