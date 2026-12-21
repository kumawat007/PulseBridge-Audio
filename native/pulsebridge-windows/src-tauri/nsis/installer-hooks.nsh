; Silent helper hook during NSIS .exe installation
; Allow PulseBridge through Windows Defender Firewall (Public/Private Wi-Fi/Hotspot)
; and stage virtual audio driver INF if placed beside the installer.
!macro NSIS_HOOK_POSTINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge"'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="PulseBridge" dir=in action=allow program="$INSTDIR\pulsebridge-desktop.exe" enable=yes profile=any'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="PulseBridge Out" dir=out action=allow program="$INSTDIR\pulsebridge-desktop.exe" enable=yes profile=any'
  IfFileExists "$INSTDIR\driver\PulseVirtualMic.inf" 0 +2
    nsExec::ExecToLog 'pnputil.exe /add-driver "$INSTDIR\driver\PulseVirtualMic.inf" /install'
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge Out"'
!macroend
