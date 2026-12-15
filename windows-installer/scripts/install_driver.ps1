#Requires -RunAsAdministrator
<#
.SYNOPSIS
    Install or upgrade the Lampyris Virtual Microphone kernel driver.

.DESCRIPTION
    Called by the Lampyris Windows installer (Inno Setup) with administrator
    privileges, or run standalone from an elevated PowerShell prompt.

    Steps:
      1. Validate all required signed driver files in -DriverDir.
      2. Trust lampyris-mic.cer in LocalMachine\Root and LocalMachine\TrustedPublisher.
      3. Ensure Windows Test Signing Mode is enabled (exits with code 2 if Secure Boot blocks it).
      4. Purge stale ComponentizedAudioSample.inf packages from the Driver Store.
      5. Create the root-enumerated device node (Root\sysvad_ComponentizedAudioSample) if absent,
         then install/update the driver via UpdateDriverForPlugAndPlayDevicesW.

    Exit codes:
      0    - Success (no reboot reported)
      3010 - Success, reboot required (normal for kernel audio driver install)
      2    - Secure Boot blocked enabling Test Signing Mode
      1    - General failure (see %TEMP%\lampyris-driver-install.log)
#>
param(
    [Parameter(Mandatory = $true)]
    [string]$DriverDir,

    [switch]$SkipTestSigning
)

$ErrorActionPreference = 'Stop'
$LogPath = Join-Path $env:TEMP 'lampyris-driver-install.log'

function Write-Log {
    param([string]$Message, [string]$Level = 'INFO')
    $stamp = Get-Date -Format 'yyyy-MM-dd HH:mm:ss'
    $line = "[$stamp] [$Level] $Message"
    Add-Content -Path $LogPath -Value $line -Encoding UTF8
    Write-Host $line
}

Set-Content -Path $LogPath -Value "=== Lampyris Driver Install ($(Get-Date -Format 'o')) ===" -Encoding UTF8

# ---------------------------------------------------------------------------
# Win32 SetupAPI + newdev.dll helper for root-enumerated virtual devices
# ---------------------------------------------------------------------------
$SetupApiSource = @'
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;

public static class LampyrisDeviceSetup
{
    public static readonly Guid MediaClassGuid = new Guid("4d36e96c-e325-11ce-bfc1-08002be10318");
    private const uint DICD_GENERATE_ID = 0x00000001;
    private const uint SPDRP_HARDWAREID = 0x00000001;
    private const uint DIF_REMOVE = 0x00000005;
    private const uint DIF_REGISTERDEVICE = 0x00000019;
    private const uint INSTALLFLAG_FORCE = 0x00000001;
    private static readonly IntPtr INVALID_HANDLE_VALUE = new IntPtr(-1);

    [StructLayout(LayoutKind.Sequential)]
    private struct SP_DEVINFO_DATA
    {
        public uint cbSize;
        public Guid ClassGuid;
        public uint DevInst;
        public IntPtr Reserved;
    }

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr SetupDiGetClassDevsW(
        ref Guid classGuid,
        IntPtr enumerator,
        IntPtr hwndParent,
        uint flags);

    [DllImport("setupapi.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetupDiEnumDeviceInfo(
        IntPtr deviceInfoSet,
        uint memberIndex,
        ref SP_DEVINFO_DATA deviceInfoData);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetupDiGetDeviceRegistryPropertyW(
        IntPtr deviceInfoSet,
        ref SP_DEVINFO_DATA deviceInfoData,
        uint property,
        out uint propertyRegDataType,
        byte[] propertyBuffer,
        uint propertyBufferSize,
        out uint requiredSize);

    [DllImport("setupapi.dll", SetLastError = true)]
    private static extern IntPtr SetupDiCreateDeviceInfoList(
        ref Guid classGuid,
        IntPtr hwndParent);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetupDiCreateDeviceInfoW(
        IntPtr deviceInfoSet,
        string deviceName,
        ref Guid classGuid,
        string deviceDescription,
        IntPtr hwndParent,
        uint creationFlags,
        ref SP_DEVINFO_DATA deviceInfoData);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetupDiSetDeviceRegistryPropertyW(
        IntPtr deviceInfoSet,
        ref SP_DEVINFO_DATA deviceInfoData,
        uint property,
        byte[] propertyBuffer,
        uint propertyBufferSize);

    [DllImport("setupapi.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetupDiCallClassInstaller(
        uint installFunction,
        IntPtr deviceInfoSet,
        ref SP_DEVINFO_DATA deviceInfoData);

    [DllImport("setupapi.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetupDiDestroyDeviceInfoList(IntPtr deviceInfoSet);

    [DllImport("newdev.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool UpdateDriverForPlugAndPlayDevicesW(
        IntPtr hwndParent,
        string hardwareId,
        string fullInfPath,
        uint installFlags,
        [MarshalAs(UnmanagedType.Bool)] out bool bRebootRequired);

    private static bool DeviceMatchesHardwareId(IntPtr devInfoSet, ref SP_DEVINFO_DATA devData, string targetHwId)
    {
        uint regType;
        uint requiredSize;
        SetupDiGetDeviceRegistryPropertyW(devInfoSet, ref devData, SPDRP_HARDWAREID, out regType, null, 0, out requiredSize);
        if (requiredSize == 0)
        {
            return false;
        }

        byte[] buffer = new byte[requiredSize];
        if (!SetupDiGetDeviceRegistryPropertyW(devInfoSet, ref devData, SPDRP_HARDWAREID, out regType, buffer, requiredSize, out requiredSize))
        {
            return false;
        }

        string decoded = Encoding.Unicode.GetString(buffer);
        string[] ids = decoded.Split(new[] { '\0' }, StringSplitOptions.RemoveEmptyEntries);
        foreach (string id in ids)
        {
            if (string.Equals(id, targetHwId, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }
        return false;
    }

    public static int CountDevices(string hardwareId)
    {
        Guid classGuid = MediaClassGuid;
        IntPtr devInfoSet = SetupDiGetClassDevsW(ref classGuid, IntPtr.Zero, IntPtr.Zero, 0);
        if (devInfoSet == INVALID_HANDLE_VALUE)
        {
            throw new Win32Exception(Marshal.GetLastWin32Error(), "SetupDiGetClassDevsW failed");
        }

        try
        {
            int count = 0;
            uint index = 0;
            while (true)
            {
                SP_DEVINFO_DATA devData = new SP_DEVINFO_DATA();
                devData.cbSize = (uint)Marshal.SizeOf(typeof(SP_DEVINFO_DATA));
                if (!SetupDiEnumDeviceInfo(devInfoSet, index, ref devData))
                {
                    break;
                }
                if (DeviceMatchesHardwareId(devInfoSet, ref devData, hardwareId))
                {
                    count++;
                }
                index++;
            }
            return count;
        }
        finally
        {
            SetupDiDestroyDeviceInfoList(devInfoSet);
        }
    }

    public static bool EnsureRootDeviceAndInstall(string hardwareId, string fullInfPath)
    {
        int existingCount = CountDevices(hardwareId);
        IntPtr createdSet = INVALID_HANDLE_VALUE;
        SP_DEVINFO_DATA createdData = new SP_DEVINFO_DATA();
        bool createdNew = false;

        try
        {
            if (existingCount == 0)
            {
                Guid classGuid = MediaClassGuid;
                createdSet = SetupDiCreateDeviceInfoList(ref classGuid, IntPtr.Zero);
                if (createdSet == INVALID_HANDLE_VALUE)
                {
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "SetupDiCreateDeviceInfoList failed");
                }

                createdData.cbSize = (uint)Marshal.SizeOf(typeof(SP_DEVINFO_DATA));
                if (!SetupDiCreateDeviceInfoW(createdSet, "MEDIA", ref classGuid, null, IntPtr.Zero, DICD_GENERATE_ID, ref createdData))
                {
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "SetupDiCreateDeviceInfoW failed");
                }

                byte[] hwIdMultiSz = Encoding.Unicode.GetBytes(hardwareId + "\0\0");
                if (!SetupDiSetDeviceRegistryPropertyW(createdSet, ref createdData, SPDRP_HARDWAREID, hwIdMultiSz, (uint)hwIdMultiSz.Length))
                {
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "SetupDiSetDeviceRegistryPropertyW(SPDRP_HARDWAREID) failed");
                }

                if (!SetupDiCallClassInstaller(DIF_REGISTERDEVICE, createdSet, ref createdData))
                {
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "SetupDiCallClassInstaller(DIF_REGISTERDEVICE) failed");
                }

                createdNew = true;
            }

            bool rebootRequired;
            if (!UpdateDriverForPlugAndPlayDevicesW(IntPtr.Zero, hardwareId, fullInfPath, INSTALLFLAG_FORCE, out rebootRequired))
            {
                int err = Marshal.GetLastWin32Error();
                if (createdNew)
                {
                    // Avoid leaving an orphaned broken devnode behind if driver binding failed.
                    SetupDiCallClassInstaller(DIF_REMOVE, createdSet, ref createdData);
                }
                throw new Win32Exception(err, "UpdateDriverForPlugAndPlayDevicesW failed (Win32 error 0x" + err.ToString("X8") + ")");
            }

            return rebootRequired;
        }
        finally
        {
            if (createdSet != INVALID_HANDLE_VALUE)
            {
                SetupDiDestroyDeviceInfoList(createdSet);
            }
        }
    }
}
'@

try {
    # -----------------------------------------------------------------------
    # 1. Validate driver files
    # -----------------------------------------------------------------------
    $DriverDir = (Resolve-Path -LiteralPath $DriverDir).Path
    $InfPath = Join-Path $DriverDir 'ComponentizedAudioSample.inf'
    $SysPath = Join-Path $DriverDir 'lampyris-mic.sys'
    $CatPath = Join-Path $DriverDir 'sysvad.cat'
    $CerPath = Join-Path $DriverDir 'lampyris-mic.cer'

    foreach ($file in @($InfPath, $SysPath, $CatPath, $CerPath)) {
        if (-not (Test-Path -LiteralPath $file)) {
            throw "Required driver file missing: $file"
        }
    }
    Write-Log "Validated signed driver package in: $DriverDir"

    # -----------------------------------------------------------------------
    # 2. Trust test-signing certificate
    # -----------------------------------------------------------------------
    $cert = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2($CerPath)
    Write-Log "Trusting certificate thumbprint $($cert.Thumbprint) ($($cert.Subject))"

    $rootOut = & certutil.exe -addstore -f Root "$CerPath" 2>&1 | Out-String
    if ($LASTEXITCODE -ne 0) {
        throw "certutil -addstore Root failed (exit $LASTEXITCODE): $rootOut"
    }
    $pubOut = & certutil.exe -addstore -f TrustedPublisher "$CerPath" 2>&1 | Out-String
    if ($LASTEXITCODE -ne 0) {
        throw "certutil -addstore TrustedPublisher failed (exit $LASTEXITCODE): $pubOut"
    }
    Write-Log "Certificate installed into Root and TrustedPublisher stores."

    # -----------------------------------------------------------------------
    # 3. Ensure Test Signing Mode is enabled
    # -----------------------------------------------------------------------
    if (-not $SkipTestSigning) {
        $bcdEnum = & bcdedit.exe /enum '{current}' 2>&1 | Out-String
        if ($bcdEnum -match '(?i)testsigning\s+Yes') {
            Write-Log "Windows Test Signing Mode is already enabled."
        } else {
            Write-Log "Enabling Windows Test Signing Mode (bcdedit /set testsigning on)..."
            $bcdSet = & bcdedit.exe /set testsigning on 2>&1 | Out-String
            if ($LASTEXITCODE -ne 0) {
                $secureBootOn = $false
                try {
                    $secureBootOn = [bool](Confirm-SecureBootUEFI)
                } catch {
                    # Legacy BIOS or unsupported cmdlet; fall back to bcdedit output inspection.
                }

                Write-Log "bcdedit /set testsigning on failed (exit $LASTEXITCODE): $($bcdSet.Trim())" 'ERROR'
                if ($secureBootOn -or $bcdSet -match '(?i)Secure Boot|policy') {
                    Write-Log "Secure Boot is preventing Test Signing Mode from being enabled." 'ERROR'
                    exit 2
                }
                throw "Failed to enable Test Signing Mode: $bcdSet"
            }
            Write-Log "Test Signing Mode enabled (will take effect after reboot)."
        }
    } else {
        Write-Log "Skipping bcdedit testsigning configuration (-SkipTestSigning)."
    }

    # -----------------------------------------------------------------------
    # 4. Purge any stale ComponentizedAudioSample packages from Driver Store
    # -----------------------------------------------------------------------
    Write-Log "Checking Driver Store for stale ComponentizedAudioSample packages..."
    $enum = & pnputil.exe /enum-drivers 2>&1 | Out-String
    $stale = $enum -split "`r?`n`r?`n" |
        Where-Object { $_ -match '(?i)componentizedaudiosample\.inf' } |
        ForEach-Object { if ($_ -match '(?i)\b(oem\d+\.inf)\b') { $Matches[1] } } |
        Select-Object -Unique

    if ($stale) {
        foreach ($oem in $stale) {
            Write-Log "Deleting stale driver package: $oem"
            $delOut = & pnputil.exe /delete-driver $oem /uninstall /force 2>&1 | Out-String
            Write-Log "pnputil /delete-driver $oem -> exit $LASTEXITCODE $($delOut.Trim())"
        }
    } else {
        Write-Log "No stale ComponentizedAudioSample packages found."
    }

    # -----------------------------------------------------------------------
    # 5. Register root device node (if absent) and install INF
    # -----------------------------------------------------------------------
    if (-not ('LampyrisDeviceSetup' -as [type])) {
        Add-Type -TypeDefinition $SetupApiSource -Language CSharp
    }

    $hwId = 'Root\sysvad_ComponentizedAudioSample'
    $existing = [LampyrisDeviceSetup]::CountDevices($hwId)
    Write-Log "Existing $hwId device nodes before install: $existing"

    $apiReboot = [LampyrisDeviceSetup]::EnsureRootDeviceAndInstall($hwId, $InfPath)
    Write-Log "Driver installed successfully (UpdateDriverForPlugAndPlayDevicesW rebootRequired=$apiReboot)."

    # Always return 3010 (ERROR_SUCCESS_REBOOT_REQUIRED): the SYSVAD audio miniport
    # must initialize at boot for the Windows Audio Engine to expose the endpoint cleanly.
    Write-Log "Driver setup complete. Reboot required."
    exit 3010
} catch {
    Write-Log "FATAL: $($_.Exception.Message)" 'ERROR'
    Write-Log $_.ScriptStackTrace 'ERROR'
    exit 1
}
