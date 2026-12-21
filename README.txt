Game Recorder (Fabric 1.21 / 1.21.1)
Build: push to GitHub -> Actions -> "build" -> download jar (workflow also compiles the Android native encoder).
Use: /record on | off | status      Output: <game folder>/recordings/
Config (config/gamerecorder.properties): backend=auto|native|ffmpeg|avi, fps, height, bitrate (Mbps), pbo (async readback).
Native backend = hardware H.264, constant fps (missed frames are duplicated), small MP4. Always /record off before quitting.
