; Windows installer: for the current user, so it needs no administrator password and can update itself.
[Setup]
AppId={{6C0B8E0E-7B0B-4C36-9C5E-5B7E3A51B0D7}
AppName=Streambox
AppVersion=1.0.{#Build}
AppPublisher=Streambox
DefaultDirName={localappdata}\Programs\Streambox
DisableProgramGroupPage=yes
DisableDirPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir=..
OutputBaseFilename=Streambox-Windows-Setup
SetupIconFile=icon.ico
UninstallDisplayIcon={app}\Streambox.exe
Compression=lzma2
SolidCompression=yes
CloseApplications=force
WizardStyle=modern
[InstallDelete]
Type: filesandordirs; Name: "{app}\_internal"
[Files]
Source: "..\dist\Streambox\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion
[Icons]
Name: "{autoprograms}\Streambox"; Filename: "{app}\Streambox.exe"
Name: "{autodesktop}\Streambox"; Filename: "{app}\Streambox.exe"
[Run]
Filename: "{app}\Streambox.exe"; Description: "Open Streambox"; Flags: nowait postinstall skipifsilent
Filename: "{app}\Streambox.exe"; Flags: nowait; Check: Again
[Code]
function Again: Boolean;
begin
  Result := Pos('/RUNAPP', UpperCase(GetCmdTail)) > 0;
end;
