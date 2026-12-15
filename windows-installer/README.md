# Lampyris Windows Installer

Builds a standalone 64-bit Windows installer (`Lampyris-Setup-<version>-x64.exe`) using **Inno Setup 6**.

## What the Installer Bundles & Does

1. **Lampyris Desktop Hub (`lampyris.exe`)**
   - Installs to `C:\Program Files\Lampyris` with Start Menu + optional Desktop shortcuts and an Add/Remove Programs entry.
   - Launches cleanly with no console window and an embedded Lampyris icon.
2. **Lampyris Virtual Microphone Driver (Optional, checked by default)**
   - Installs the test certificate (`lampyris-mic.cer`) into `LocalMachine\Root` and `LocalMachine\TrustedPublisher`.
   - Enables Windows Test Signing Mode (`bcdedit /set testsigning on`) — detects Secure Boot and shows clear instructions if blocked.
   - Purges any stale `ComponentizedAudioSample.inf` packages from the Driver Store.
   - Creates the root-enumerated virtual device (`Root\sysvad_ComponentizedAudioSample`) if absent, installs/updates the driver via `UpdateDriverForPlugAndPlayDevicesW`, and prompts to reboot.
3. **Clean Uninstaller**
   - Removes the `Root\sysvad_ComponentizedAudioSample` device node, deletes all `ComponentizedAudioSample.inf` packages from the Driver Store, and removes our test certificate thumbprint.
   - Optionally asks whether to remove saved pairing certificates & logs (`%APPDATA%\lampyris`, `%LOCALAPPDATA%\lampyris`).
   - Leaves Windows Test Signing Mode untouched so other test-signed drivers aren't disrupted.

> **USB mode note:** ADB (`adb.exe`) is not bundled. Wi-Fi mode works out of the box; for USB mode, install Android Platform Tools and ensure `adb` is on `PATH`.

## Prerequisites (Windows Build Machine)

1. **Rust toolchain** (`x86_64-pc-windows-msvc` + Visual Studio C++ Build Tools)
2. **Inno Setup 6**:
   ```powershell
   winget install JRSoftware.InnoSetup
   ```
3. **Signed driver package** in `windows-driver\lampyris-sysvad\TabletAudioSample\x64\SignedPackage\` (`lampyris-mic.sys`, `ComponentizedAudioSample.inf`, `sysvad.cat`, `lampyris-mic.cer`).
   - Note: `windows-driver/**/x64/` is git-ignored, so either build + sign the driver on your Windows build box (`-RebuildDriver`) or pass `-DriverDir <path>` pointing to your signed package folder.

## Building the Installer

From the repo root in PowerShell:

```powershell
# Standard build (uses existing SignedPackage + builds pc-client release binary)
powershell -ExecutionPolicy Bypass -File .\windows-installer\build_installer.ps1

# Rebuild & re-sign the kernel driver first, then package everything
powershell -ExecutionPolicy Bypass -File .\windows-installer\build_installer.ps1 -RebuildDriver

# Fast iteration on installer changes (reuses existing lampyris.exe)
powershell -ExecutionPolicy Bypass -File .\windows-installer\build_installer.ps1 -SkipRustBuild
```

Output: `windows-installer\dist\Lampyris-Setup-<version>-x64.exe`

## Troubleshooting Logs

- Driver install log: `%TEMP%\lampyris-driver-install.log`
- Driver uninstall log: `%TEMP%\lampyris-driver-uninstall.log`
- App runtime log: `%LOCALAPPDATA%\lampyris\lampyris.log`
