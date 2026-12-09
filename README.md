# CosFkAod

LSPosed module for ColorOS: use **全景沉浸 (panoramic AOD)** while a third-party theme is applied.

- `com.oplus.aod`: lifts the "third-party theme" check (`Y2.a.k`) that blocks panoramic, hides it in settings, and resets it to classic on start; also prevents `MigrationService` theme-preview sync (`h3.e.b`) from pushing `aodType=0` to `InspirationThemeProvider` while panoramic is active.
- `com.android.systemui`: makes the AOD window transparent in panoramic mode (`SmoothTransitionController.shouldWindowBeTransparent`), restoring the fade/dim transition that a third-party lock style otherwise loses (系统界面 17.99.02); also cleans up stale/dangling `OplusPanoramicAODLightController` light-sensor state on wakeup and before new sleep cycles so panoramic AOD does not stay stuck at screen-on brightness.
- Theme store (`com.heytap.themestore` 17.22.1 / `com.oplus.themestore` 17.11.18): blocks `AodUtils` from dropping `Setting_AodState` to `0` while panoramic is active (avoiding `2 -> 0 -> 2` state pulses), with the apply-step restore kept as fallback.

Scope: 息屏 (com.oplus.aod) + 系统界面 + 主题商店 + 主题基础服务, then reboot. Pick 全景沉浸 in AOD settings (not 灵感接续, which needs theme animation).

Names are obfuscated and build-specific (息屏 17.001.0021). Log tag: `CosFkAod`.

CI builds debug on every push; signed release when the `SIGNING_PASSWORD` secret is set. Publishing a GitHub Release (or running the `Release` workflow manually) builds and attaches the signed APK, and syncs metadata + release to `Xposed-Modules-Repo/io.github.sqmy_dor.panoramicaod` when `XPOSED_REPO_TOKEN` is configured.

## License

Apache License 2.0, see [LICENSE](LICENSE).
