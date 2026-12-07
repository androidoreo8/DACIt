# DACIt 0.1
1. DAP: enable USB tethering, install app, tap "Start receiver". Default tether IP is usually 192.168.42.129 (check Settings > About > IP).
2. Source Android: needs USB-Ethernet host support for the tether link (RNDIS is often unsupported; same-Wi-Fi works with the DAP's Wi-Fi IP). Enter the DAP IP, tap "Start sending".
3. Windows: run windows_sender.py <DAP IP>. Windows loads RNDIS automatically.
Open in Android Studio (it generates the Gradle wrapper). Audio from apps that opt out of capture (e.g. some streaming apps) is silent.
