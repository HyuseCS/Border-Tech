; Lampyris Windows Installer (Inno Setup 6)
; Build via: powershell -ExecutionPolicy Bypass -File .\build_installer.ps1

#ifndef MyAppVersion
  #define MyAppVersion "1.1.0"
#endif

#ifndef MyAppNumericVersion
  #define MyAppNumericVersion "1.1.0.0"
#endif

#ifndef ClientExePath
  #define ClientExePath "..\pc-client\target\release\lampyris.exe"
#endif

#ifndef DriverSourceDir
  #define DriverSourceDir "..\windows-driver\lampyris-sysvad\TabletAudioSample\x64\SignedPackage"
#endif

#define MyAppName "Lampyris"
#define MyAppPublisher "Border Tech"
#define MyAppURL "https://github.com/HyuseCS/project-m"
#define MyAppExeName "lampyris.exe"

[Setup]
AppId={{8F3B6E2A-4D1C-4B9E-9A7F-2C5E8D1B4F30}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppVerName={#MyAppName} {#MyAppVersion}
AppPublisher={#MyAppPublisher}
AppPublisherURL={#MyAppURL}
AppSupportURL={#MyAppURL}
AppUpdatesURL={#MyAppURL}
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin
OutputDir=dist
OutputBaseFilename=Lampyris-Setup-{#MyAppVersion}-x64
SetupIconFile=..\pc-client\ui\lampyris.ico
UninstallDisplayIcon={app}\lampyris.ico
UninstallDisplayName={#MyAppName}
WizardStyle=modern
WizardImageFile=assets\wizard_banner.bmp
WizardSmallImageFile=assets\wizard_small.bmp
Compression=lzma2/max
SolidCompression=yes
CloseApplications=yes
RestartApplications=no
VersionInfoVersion={#MyAppNumericVersion}
VersionInfoCompany={#MyAppPublisher}
VersionInfoProductName={#MyAppName}
VersionInfoDescription={#MyAppName} Wireless Audio Hub Setup

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Types]
Name: "full"; Description: "Full installation (Lampyris Hub + Virtual Microphone Driver)"
Name: "compact"; Description: "Lampyris Hub only (skip driver installation)"
Name: "custom"; Description: "Custom installation"; Flags: iscustom

[Components]
Name: "app"; Description: "Lampyris Desktop Hub"; Types: full compact custom; Flags: fixed
Name: "driver"; Description: "Lampyris Virtual Microphone Driver (Test-Signed — requires reboot)"; Types: full custom

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"; Components: app
Name: "skiptestsigning"; Description: "Skip enabling Windows Test Signing Mode (check if already configured)"; GroupDescription: "Driver options:"; Components: driver; Flags: unchecked

[Files]
; Desktop Hub
Source: "{#ClientExePath}"; DestDir: "{app}"; Components: app; Flags: ignoreversion
Source: "..\pc-client\ui\lampyris.ico"; DestDir: "{app}"; Components: app; Flags: ignoreversion

; Virtual Microphone Driver (SignedPackage)
Source: "{#DriverSourceDir}\lampyris-mic.sys"; DestDir: "{app}\driver"; Components: driver; Flags: ignoreversion
Source: "{#DriverSourceDir}\ComponentizedAudioSample.inf"; DestDir: "{app}\driver"; Components: driver; Flags: ignoreversion
Source: "{#DriverSourceDir}\sysvad.cat"; DestDir: "{app}\driver"; Components: driver; Flags: ignoreversion
Source: "{#DriverSourceDir}\lampyris-mic.cer"; DestDir: "{app}\driver"; Components: driver; Flags: ignoreversion

; Driver install/uninstall helpers
Source: "scripts\install_driver.ps1"; DestDir: "{app}\scripts"; Components: driver; Flags: ignoreversion
Source: "scripts\uninstall_driver.ps1"; DestDir: "{app}\scripts"; Components: driver; Flags: ignoreversion

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; IconFilename: "{app}\lampyris.ico"; Components: app
Name: "{group}\Uninstall {#MyAppName}"; Filename: "{uninstallexe}"; Components: app
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; IconFilename: "{app}\lampyris.ico"; Tasks: desktopicon

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent; Check: not ShouldRestartAfterDriver

[UninstallRun]
Filename: "{sys}\WindowsPowerShell\v1.0\powershell.exe"; Parameters: "-NoProfile -ExecutionPolicy Bypass -File ""{app}\scripts\uninstall_driver.ps1"" -DriverDir ""{app}\driver"""; Flags: runhidden waituntilterminated; RunOnceId: "UninstallLampyrisDriver"; Check: HasDriverUninstaller

[Code]
var
  DriverNeedsReboot: Boolean;

function ShouldRestartAfterDriver: Boolean;
begin
  Result := DriverNeedsReboot;
end;

function NeedRestart: Boolean;
begin
  Result := DriverNeedsReboot;
end;

function HasDriverUninstaller: Boolean;
begin
  Result := FileExists(ExpandConstant('{app}\scripts\uninstall_driver.ps1'));
end;

procedure InitializeWizard;
begin
  DriverNeedsReboot := False;
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  PsExe: String;
  ScriptPath: String;
  DriverDir: String;
  Params: String;
  ResultCode: Integer;
begin
  if (CurStep = ssPostInstall) and WizardIsComponentSelected('driver') then
  begin
    PsExe := ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe');
    ScriptPath := ExpandConstant('{app}\scripts\install_driver.ps1');
    DriverDir := ExpandConstant('{app}\driver');

    Params := '-NoProfile -ExecutionPolicy Bypass -File "' + ScriptPath + '" -DriverDir "' + DriverDir + '"';
    if WizardIsTaskSelected('skiptestsigning') then
      Params := Params + ' -SkipTestSigning';

    WizardForm.StatusLabel.Caption := 'Installing Lampyris Virtual Microphone driver...';

    if Exec(PsExe, Params, '', SW_HIDE, ewWaitUntilTerminated, ResultCode) then
    begin
      if (ResultCode = 0) or (ResultCode = 3010) then
      begin
        DriverNeedsReboot := True;
      end
      else if ResultCode = 2 then
      begin
        if not WizardSilent then
          MsgBox(
            'Lampyris Desktop Hub was installed, but Windows Secure Boot blocked enabling Test Signing Mode.' + #13#10 + #13#10 +
            'Because the Lampyris Virtual Microphone driver is currently test-signed:' + #13#10 +
            '  1. Disable Secure Boot in your UEFI/BIOS settings.' + #13#10 +
            '  2. Boot back into Windows and re-run this installer (or run "' + ScriptPath + '" as Administrator).' + #13#10 + #13#10 +
            'Detailed log: %TEMP%\lampyris-driver-install.log',
            mbError, MB_OK);
      end
      else
      begin
        if not WizardSilent then
          MsgBox(
            'Lampyris Virtual Microphone driver installation failed (exit code ' + IntToStr(ResultCode) + ').' + #13#10 + #13#10 +
            'Lampyris Desktop Hub was still installed. Please inspect:' + #13#10 +
            '%TEMP%\lampyris-driver-install.log',
            mbError, MB_OK);
      end;
    end
    else
    begin
      if not WizardSilent then
        MsgBox(
          'Could not launch PowerShell to install the Lampyris Virtual Microphone driver.' + #13#10 +
          'You can run "' + ScriptPath + '" manually from an elevated PowerShell prompt.',
          mbError, MB_OK);
    end;
  end;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  ConfigDir: String;
  LogDir: String;
begin
  if CurUninstallStep = usPostUninstall then
  begin
    ConfigDir := ExpandConstant('{userappdata}\lampyris');
    LogDir := ExpandConstant('{localappdata}\lampyris');

    if (DirExists(ConfigDir) or DirExists(LogDir)) and (not UninstallSilent) then
    begin
      if MsgBox(
        'Do you also want to remove saved Lampyris pairing certificates and logs?' + #13#10 + #13#10 +
        'Choose No if you plan to reinstall or upgrade Lampyris.',
        mbConfirmation, MB_YESNO or MB_DEFBUTTON2) = IDYES then
      begin
        if DirExists(ConfigDir) then
          DelTree(ConfigDir, True, True, True);
        if DirExists(LogDir) then
          DelTree(LogDir, True, True, True);
      end;
    end;
  end;
end;
