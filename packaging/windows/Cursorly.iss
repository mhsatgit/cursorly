[Setup]
AppId=Cursorly.WindowsHost
AppName=Cursorly
AppVersion={#AppVersion}
AppPublisher=Cursorly Contributors
AppPublisherURL=https://github.com/mhsatgit/cursorly
AppSupportURL=https://github.com/mhsatgit/cursorly/issues
DefaultDirName={localappdata}\Programs\Cursorly
DefaultGroupName=Cursorly
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
Compression=lzma2/max
SolidCompression=yes
OutputDir={#OutputDir}
OutputBaseFilename=Cursorly-Setup-x64
UninstallDisplayIcon={app}\Cursorly.exe
VersionInfoVersion={#AppVersion}
VersionInfoDescription=Cursorly Windows host setup
WizardStyle=modern
CloseApplications=yes
RestartApplications=no

[Files]
Source: "{#PayloadDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "..\..\LICENSE"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{userprograms}\Cursorly\Cursorly"; Filename: "{app}\Cursorly.exe"; WorkingDir: "{app}"

[Run]
Filename: "{app}\Cursorly.exe"; Description: "Launch Cursorly"; WorkingDir: "{app}"; Flags: postinstall nowait skipifsilent unchecked
