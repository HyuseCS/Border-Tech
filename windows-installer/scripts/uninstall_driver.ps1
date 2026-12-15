#Requires -RunAsAdministrator
<#
.SYNOPSIS
    Uninstall the Lampyris Virtual Microphone kernel driver cleanly.

.DESCRIPTION
    Called by the Lampyris Windows uninstaller (Inno Setup) before program files
    are removed, or run standalone from an elevated PowerShell prompt.

    Steps:
      1. Remove all Root\sysvad_ComponentizedAudioSample device nodes via SetupAPI.
      2. Delete all ComponentizedAudioSample.inf packages from the Driver Store.
      3. Remove the Lampyris test certificate (matching lampyris-mic.cer thumbprint)
         from LocalMachine\Root and LocalMachine\TrustedPublisher.

    Note: Windows Test Signing Mode (bcdedit testsigning) is intentionally left
    unchanged so other test-signed drivers on the system are not disrupted.
#>
param(
    [string]$DriverDir = ''
)

$ErrorActionPreference = 'Continue'
$LogPath = Join-Path $env:TEMP 'lampyris-driver-uninstall.log'

function Write-Log {
    param([string]$Message, [string]$Level = 'INFO')
    $stamp = Get-Date -Format 'yyyy-MM-dd HH:mm:ss'
    $line = "[$stamp] [$Level] $Message"
    Add-Content -Path $LogPath -Value $line -Encoding UTF8
    Write-Host $line
}

Set-Content -Path $LogPath -Value "=== Lampyris Driver Uninstall ($(Get-Date -Format 'o')) ===" -Encoding UTF8

$RemoveHelperSource = @'
using System;
using System.Runtime.InteropServices;
using System.Text;

public static class LampyrisDeviceCleanup
{
    private static readonly Guid MediaClassGuid = new Guid("4d36e96c-e325-11ce-bfc1-08002be10318");
    private const uint SPDRP_HARDWAREID = 0x00000001;
    private const uint DIF_REMOVE = 0x00000005;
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
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetupDiCallClassInstaller(
        uint installFunction,
        IntPtr deviceInfoSet,
        ref SP_DEVINFO_DATA deviceInfoData);

    [DllImport("setupapi.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetupDiDestroyDeviceInfoList(IntPtr deviceInfoSet);

    public static int RemoveDevicesByHardwareId(string targetHwId)
    {
        Guid classGuid = MediaClassGuid;
        IntPtr devInfoSet = SetupDiGetClassDevsW(ref classGuid, IntPtr.Zero, IntPtr.Zero, 0);
        if (devInfoSet == INVALID_HANDLE_VALUE)
        {
            return 0;
        }

        int removed = 0;
        try
        {
            uint index = 0;
            while (true)
            {
                SP_DEVINFO_DATA devData = new SP_DEVINFO_DATA();
                devData.cbSize = (uint)Marshal.SizeOf(typeof(SP_DEVINFO_DATA));
                if (!SetupDiEnumDeviceInfo(devInfoSet, index, ref devData))
                {
                    break;
                }

                uint regType;
                uint requiredSize;
                SetupDiGetDeviceRegistryPropertyW(devInfoSet, ref devData, SPDRP_HARDWAREID, out regType, null, 0, out requiredSize);
                if (requiredSize > 0)
                {
                    byte[] buffer = new byte[requiredSize];
                    if (SetupDiGetDeviceRegistryPropertyW(devInfoSet, ref devData, SPDRP_HARDWAREID, out regType, buffer, requiredSize, out requiredSize))
                    {
                        string[] ids = Encoding.Unicode.GetString(buffer).Split(new[] { '\0' }, StringSplitOptions.RemoveEmptyEntries);
                        foreach (string id in ids)
                        {
                            if (string.Equals(id, targetHwId, StringComparison.OrdinalIgnoreCase))
                            {
                                if (SetupDiCallClassInstaller(DIF_REMOVE, devInfoSet, ref devData))
                                {
                                    removed++;
                                }
                                break;
                            }
                        }
                    }
                }
                index++;
            }
        }
        finally
        {
            SetupDiDestroyDeviceInfoList(devInfoSet);
        }
        return removed;
    }
}
'@

try {
    # -----------------------------------------------------------------------
    # 1. Remove root-enumerated virtual microphone device node(s)
    # -----------------------------------------------------------------------
    if (-not ('LampyrisDeviceCleanup' -as [type])) {
        Add-Type -TypeDefinition $RemoveHelperSource -Language CSharp
    }
    $hwId = 'Root\sysvad_ComponentizedAudioSample'
    $removed = [LampyrisDeviceCleanup]::RemoveDevicesByHardwareId($hwId)
    Write-Log "Removed $removed device node(s) matching $hwId."

    # -----------------------------------------------------------------------
    # 2. Delete all ComponentizedAudioSample packages from Driver Store
    # -----------------------------------------------------------------------
    $enum = & pnputil.exe /enum-drivers 2>&1 | Out-String
    $packages = $enum -split "`r?`n`r?`n" |
        Where-Object { $_ -match '(?i)componentizedaudiosample\.inf' } |
        ForEach-Object { if ($_ -match '(?i)\b(oem\d+\.inf)\b') { $Matches[1] } } |
        Select-Object -Unique

    if ($packages) {
        foreach ($oem in $packages) {
            Write-Log "Removing driver store package: $oem"
            $delOut = & pnputil.exe /delete-driver $oem /uninstall /force 2>&1 | Out-String
            Write-Log "pnputil /delete-driver $oem -> exit $LASTEXITCODE $($delOut.Trim())"
        }
    } else {
        Write-Log "No ComponentizedAudioSample driver packages found in Driver Store."
    }

    # -----------------------------------------------------------------------
    # 3. Remove our test certificate by exact thumbprint (if present)
    # -----------------------------------------------------------------------
    if ($DriverDir -and (Test-Path -LiteralPath (Join-Path $DriverDir 'lampyris-mic.cer'))) {
        $cerPath = Join-Path $DriverDir 'lampyris-mic.cer'
        $cert = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2($cerPath)
        $thumb = $cert.Thumbprint
        Write-Log "Removing Lampyris test certificate thumbprint $thumb from Root and TrustedPublisher..."

        foreach ($store in @('Cert:\LocalMachine\Root', 'Cert:\LocalMachine\TrustedPublisher')) {
            $itemPath = Join-Path $store $thumb
            if (Test-Path -LiteralPath $itemPath) {
                Remove-Item -LiteralPath $itemPath -Force
                Write-Log "Removed $itemPath"
            }
        }
    } else {
        Write-Log "lampyris-mic.cer not found in DriverDir; skipping certificate cleanup."
    }

    Write-Log "Lampyris driver uninstall complete."
    exit 0
} catch {
    Write-Log "WARNING: $($_.Exception.Message)" 'WARN'
    # Never block Inno Setup uninstall from finishing app file removal.
    exit 0
}
