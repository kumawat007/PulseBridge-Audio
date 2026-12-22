; Silent helper hook during NSIS .exe installation
; Allow PulseBridge through Windows Defender Firewall:
; - Full access on Private / Domain Wi-Fi
; - Only UDP 59150 (LAN-locked hello/control) + 5353 (mDNS) on Public profile
;   so Home Wi-Fi works out of the box even when Windows defaults Wi-Fi to Public.
; - Rust engine itself rejects non-LAN IPs and locks to the paired phone IP.
!macro NSIS_HOOK_POSTINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge Public UDP"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge Out"'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="PulseBridge" dir=in action=allow program="$INSTDIR\pulsebridge-desktop.exe" enable=yes profile=private,domain'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="PulseBridge Public UDP" dir=in action=allow program="$INSTDIR\pulsebridge-desktop.exe" protocol=UDP localport=59150,5353 enable=yes profile=public'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="PulseBridge Out" dir=out action=allow program="$INSTDIR\pulsebridge-desktop.exe" protocol=UDP enable=yes profile=any'
  IfFileExists "$INSTDIR\driver\PulseVirtualMic.inf" 0 +2
    nsExec::ExecToLog 'pnputil.exe /add-driver "$INSTDIR\driver\PulseVirtualMic.inf" /install'
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge Public UDP"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="PulseBridge Out"'
!macroend
