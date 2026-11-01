#!/usr/bin/env python3
from pathlib import Path
import sys

HERE=Path(__file__).resolve().parent.parent
ROOT=Path(sys.argv[1]).resolve()
SOURCE=ROOT/"app/src/main/java/com/a0soft/gphone/camonitor"
assert (SOURCE/"MainActivity.kt").exists()
updates={}
def replace(path,old,new):
    f=SOURCE/path
    s=updates.get(f,f.read_text(encoding="utf8"))
    if s.count(old)!=1: raise RuntimeError("Cannot patch: "+str(path)+" occurrence="+str(s.count(old)))
    updates[f]=s.replace(old,new,1)

replace("data/webrtc/WebRtcManager.kt",'''    private val iceServers = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
    )''','''    private val turnConfigRepository = TurnConfigRepository(context.applicationContext)''')

replace("data/webrtc/WebRtcManager.kt",'''        AppLogger.i(tag, "Creating new PeerConnection for $peerId with ${iceServers.size} ICE servers")

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }''','''        val turnConfig = try {
            turnConfigRepository.load().also { it.validate() }
        } catch (e: Exception) {
            AppLogger.e(tag, "TURN settings could not be read: ${e.javaClass.simpleName}")
            return null
        }
        val iceServers = turnConfigRepository.iceServers(turnConfig)
        AppLogger.i(tag, "Creating PeerConnection for $peerId, relayOnly=${turnConfig.forceRelay}")

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            if (turnConfig.forceRelay) iceTransportsType = PeerConnection.IceTransportsType.RELAY
        }''')

replace("ui/home/HomeScreen.kt",'''    onOpenLogs: () -> Unit,
    onOpenAbout: () -> Unit''','''    onOpenLogs: () -> Unit,
    onOpenTurnSettings: () -> Unit,
    onOpenAbout: () -> Unit''')
replace("ui/home/HomeScreen.kt",'''                actions = {
                    IconButton(onClick = { showLanguageDialog = true })''','''                actions = {
                    IconButton(onClick = onOpenTurnSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Remote access / TURN")
                    }
                    IconButton(onClick = { showLanguageDialog = true })''')
replace("MainActivity.kt",'''import com.a0soft.gphone.camonitor.ui.home.HomeScreen''','''import com.a0soft.gphone.camonitor.ui.home.HomeScreen
import com.a0soft.gphone.camonitor.ui.settings.TurnSettingsScreen''')
replace("MainActivity.kt",'''    MANAGE_DEVICES,
    LOGS,
    ABOUT''','''    MANAGE_DEVICES,
    LOGS,
    TURN_SETTINGS,
    ABOUT''')
replace("MainActivity.kt",'''                    onOpenLogs = { navigateTo(AppScreen.LOGS) },
                    onOpenAbout''','''                    onOpenLogs = { navigateTo(AppScreen.LOGS) },
                    onOpenTurnSettings = { navigateTo(AppScreen.TURN_SETTINGS) },
                    onOpenAbout''')
replace("MainActivity.kt",'''            AppScreen.ABOUT -> {
                AboutScreen(''','''            AppScreen.TURN_SETTINGS -> {
                TurnSettingsScreen(onBack = { navigateBack() })
            }
            AppScreen.ABOUT -> {
                AboutScreen(''')
replace("ui/viewer/ViewerModeScreen.kt",'''                    AppLogger.e("ViewerMode", "WebRTC connection failed (potential symmetric NAT traversal failure)")''','''                    AppLogger.e("ViewerMode", "WebRTC failed (ICE/STUN/TURN/signaling/network). Check diagnostics.")''')
replace("ui/viewer/ViewerModeScreen.kt",'''                    Text(stringResource(R.string.viewer_symmetric_nat_desc))''','''                    Text("WebRTC connection failed. Check internet, signaling and TURN credentials. Symmetric NAT is only one possible cause.")''')

extra={
    SOURCE/"data/webrtc/TurnConfigRepository.kt": HERE/"src/TurnConfigRepository.kt",
    SOURCE/"ui/settings/TurnSettingsScreen.kt": HERE/"src/TurnSettingsScreen.kt",
}
for f in extra:
    if f.exists(): raise RuntimeError("Already patched: "+str(f))
for f,v in updates.items(): f.write_text(v,encoding="utf8")
for dest,src in extra.items():
    dest.parent.mkdir(parents=True,exist_ok=True)
    dest.write_bytes(src.read_bytes())
# Use a separate application ID so this test app installs next to stock CamMonitor.
build_file=ROOT/"app/build.gradle.kts"
build_text=build_file.read_text(encoding="utf8")
old='applicationId = "com.a0soft.gphone.camonitor"'
if build_text.count(old)!=1: raise RuntimeError("Unexpected applicationId")
build_file.write_text(build_text.replace(old,'applicationId = "com.a0soft.gphone.camonitor.remote"',1),encoding="utf8")
strings_file=ROOT/"app/src/main/res/values/strings.xml"
strings_text=strings_file.read_text(encoding="utf8")
strings_text=strings_text.replace('<string name="app_name">CamMonitor</string>',
                                  '<string name="app_name">CamMonitor Remote</string>',1)
strings_file.write_text(strings_text,encoding="utf8")
print("CamMonitor Remote patch applied")
