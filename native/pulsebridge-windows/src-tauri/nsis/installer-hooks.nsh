; Silent helper hook during NSIS .exe installation
; Allow PulseBridge through Windows Defender Firewall on Private / Domain Wi-Fi only
; (blocks unsolicited inbound UDP on Public cafe/hotel Wi-Fi)
; and stage virtual audio driver INF if placed beside the installer.
!macro NSIS_HOOK_POSTINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge Out"'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="PulseBridge" dir=in action=allow program="$INSTDIR\pulsebridge-desktop.exe" enable=yes profile=private,domain'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="PulseBridge Out" dir=out action=allow program="$INSTDIR\pulsebridge-desktop.exe" enable=yes profile=private,domain'
  IfFileExists "$INSTDIR\driver\PulseVirtualMic.inf" 0 +2
    nsExec::ExecToLog 'pnputil.exe /add-driver "$INSTDIR\driver\PulseVirtualMic.inf" /install'
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge Out"'
!macroend
