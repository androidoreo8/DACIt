using System;
using System.Runtime.InteropServices;

namespace DACIt.Desktop;

/// <summary>
/// Dispatches media & volume commands from Android Receiver/Sender into Windows OS media sessions.
/// </summary>
public static class GsmtcMediaBridge
{
    private const byte VkVolumeDown = 0xAE;
    private const byte VkVolumeUp = 0xAF;
    private const byte VkMediaNextTrack = 0xB0;
    private const byte VkMediaPrevTrack = 0xB1;
    private const byte VkMediaPlayPause = 0xB3;
    private const uint KeyeventfKeyup = 0x0002;

    [DllImport("user32.dll")]
    private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);

    private static void PressKey(byte vk)
    {
        try
        {
            keybd_event(vk, 0, 0, UIntPtr.Zero);
            keybd_event(vk, 0, KeyeventfKeyup, UIntPtr.Zero);
        }
        catch { }
    }

    public static void HandleIncomingCommand(byte cmd, ref bool isPausedFlag)
    {
        switch (cmd)
        {
            case Protocol.CmdPlay:
                if (isPausedFlag) PressKey(VkMediaPlayPause);
                isPausedFlag = false;
                break;
            case Protocol.CmdPause:
                if (!isPausedFlag) PressKey(VkMediaPlayPause);
                isPausedFlag = true;
                break;
            case Protocol.CmdNext:
                PressKey(VkMediaNextTrack);
                break;
            case Protocol.CmdPrev:
                PressKey(VkMediaPrevTrack);
                break;
            case Protocol.CmdVolUp:
                PressKey(VkVolumeUp);
                break;
            case Protocol.CmdVolDown:
                PressKey(VkVolumeDown);
                break;
            case Protocol.CmdPauseStream:
                isPausedFlag = true;
                break;
            case Protocol.CmdResumeStream:
                isPausedFlag = false;
                break;
        }
    }
}
