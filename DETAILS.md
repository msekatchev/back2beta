# back2beta: details

## Build

```
./build.sh path/to/Back2Beta_1.7.9.zip
```

- The argument is the Back2Beta 1.7.9 download from [SamMaddie's thread](https://www.minecraftforum.net/forums/mapping-and-modding-java-edition/minecraft-mods/3150500-back2beta-1-7-9-mod-for-beta-1-7-3)
  (the MultiMC instance zip), or the Back2Beta jar mod from an existing instance's `jarmods/` folder.
- Needs a JDK 11+ (`javac` on `PATH` or `JAVA_HOME`), `curl`, `unzip` and `zip`. The vanilla b1.7.3 client, ASM,
  LWJGL 3.3.3 and legacy-lwjgl3 are downloaded from Mojang / Maven and checked by SHA-1.
- Output: `out/Back2Beta-1.7.9-Turbo.zip`, a complete Prism instance. It contains your copy of Back2Beta, so keep it to
  yourself.

## Install on macOS (Apple Silicon or Intel)

1. In Prism, click **Add Instance > Import**, select `out/Back2Beta-1.7.9-Turbo.zip` and click OK.
2. Copy your worlds over (see below) and press Play.

## What is in the instance

| Component | What it does |
|---|---|
| `org.lwjgl` (legacy-lwjgl3 bridge) | LWJGL 2 API on LWJGL 3.3.3 / GLFW, natives for macOS, Linux and Windows |
| `net.minecraft` b1.7.3 | the vanilla game |
| Back2Beta 1.7.9 (jar mod) | SamMaddie's mod, from your download |
| B2B-Perf (jar mod `b2b-perf.jar`) | the performance patches from `src/features/`, built by `build.sh` |
| `net.back2beta.glfwlaunch` | the AWT-free launcher from `src/launcher/` (main thread on macOS, Retina, clipboard, fullscreen) |

## Requirements

- Prism Launcher **9.0 or newer**. Older versions don't understand `compatibleJavaName`, so they won't pick Java 21 for you.
- Java 21. The easiest way is to let Prism download it: **Settings > Java**, turn on *Automatically switch to compatible Java*
  and *Automatically download Mojang Java*. Prism then puts `java-runtime-delta` (Java 21) in its own `java/` folder.
  To use a Java 21 you already have instead, open the instance's **Edit > Settings > Java**, tick *Java installation* and
  select it. Java 17 and Java 25 also work. Java 8 also starts the game, but it doesn't have ZGC, so it falls back to its
  default garbage collector.
- **If automatic Java download is off, select Java 21 yourself.** Prism inherits "Java 8 is compatible" from the
  Minecraft b1.7.3 metadata (the effective list is 8, 21, 25, 17, and that 8 cannot be removed), so with auto-download
  off (or *Automatically switch* is off and your global Java is 8, as Prism's default for old versions often is) it may
  use Java 8. The game still runs on Java 8 (tested: loads and plays), but without ZGC, and nothing else was tested
  on it. The launcher then prints `[B2B] WARNING: running on Java 1.8 ...` at the top of the game log.
  With both automatic options on, Prism picks by name (`compatibleJavaName` = `java-runtime-delta`, Java 21), which
  wins over the list.


## Install on Linux (x86_64 or arm64)

The steps are the same as on macOS. Prism's instance folder depends on how Prism was installed:

- distro package or AppImage: `~/.local/share/PrismLauncher/instances/`
- Flatpak: `~/.var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher/instances/`

Notes:
- GLFW uses **X11** by default, which means XWayland on Wayland desktops. Window icons, window positioning and mouse
  grabbing are most reliable there. To run natively on Wayland, add `-Db2b.glfwPlatform=wayland` to the instance's JVM
  arguments. With `-Db2b.glfwPlatform=auto`, GLFW chooses.
- Leave *Use system installation of GLFW/OpenAL* turned off. The instance turns it off for itself because it expects the
  bundled LWJGL 3.3.3 natives.
- Controllers (JInput) need read access to `/dev/input/event*`. On most distros that means being in the `input` group.
  Without access the game still runs, just without controller support.
- *Open texture pack folder* and *Open language pack folder* use `xdg-open`. Paste (Ctrl+V in chat and on signs) uses the
  GLFW clipboard.

## Copy your worlds and settings

Close the game first and back up your worlds. Then copy:

- `<old instance>/.minecraft/saves/<World>` to `<new instance>/.minecraft/saves/<World>`
- optional: `options.txt` (key bindings, volume and so on), `servers.dat`, `texturepacks/`, `screenshots/`

The old instance is "Back2Beta 1.7.9", in the same `instances/` folder. In Prism, select it and use **Folder** to open it.
The saves don't change, so a world can go back and forth between the two instances.

## Options (JVM arguments: Edit > Settings > Java > JVM arguments)

| Argument | Effect |
|---|---|
| `-Db2b.retina=false` | macOS: render at 1x on Retina screens (a quarter of the pixels). For weak GPUs or when you want the most FPS. The default is Retina, which is sharp. |
| `-Db2b.width=1280 -Db2b.height=720` | Starting window size in points (default 854x480). Prism's own window-size setting does not reach this launcher. |
| `-Db2b.fullscreen=true` | Start in fullscreen. F11 switches at any time; on macOS you may need fn+F11. On macOS this is native fullscreen (its own Space, like the green window button; Retina kept, the screen's resolution never changes). On Linux/Windows the window covers the monitor it is on, at that monitor's current resolution. |
| `-Db2b.glfwPlatform=x11\|wayland\|auto` | Linux display backend (default `x11`) |
| `-Db2b.monitorWaitSecs=15` | How long to wait for a screen (for example a sleeping display) before showing an error |
| `-Db2bperf.<feature>=false` | Turns off one B2B-Perf feature and restores vanilla behaviour (for troubleshooting). Features: `glx`, `chunkmap`, `pace`, `platform`. |

`-Db2bperf.platform=false` really restores the old behaviour, including its bugs:
- Paste (Ctrl+V / Cmd+V) pastes nothing (the AWT clipboard is unavailable without AWT).
- *Open texture pack folder* and *Language Packs > Open language pack folder* do nothing (the error is logged).
  Before this build, the language pack button crashed the game with a HeadlessException under the kill switch.
- Closing the window no longer saves the world first (see *Quitting and your world*).
- F11 uses the old exclusive-fullscreen path, which **on macOS switches the whole screen to a different resolution**.
- The Dock icon is the generic Java icon, and on Linux raw mouse input is always on.
- `-Db2b.retina=false` keeps working (it is an explicit choice, not part of the kill switch).

## Default settings (`.minecraft/options.txt`, only for a new instance; copying your old `options.txt` replaces them)

- **120 FPS limit, VSync off.** With B2B-Perf the game easily runs above 200 FPS; a limit just above the screen's
  refresh rate keeps input latency low without burning power. In paired runs on an M2 Air, 120 gave better frame
  pacing than 100 (fewer frames over 100 ms while flying into new terrain, higher 1%-low FPS), because Back2Beta gives
  chunk building a slice of every frame and a 100 FPS cap left less of it. *Max* (260) is fine on a Mac with a fan.
- **Far render distance, Fancy, smooth lighting, clouds** as in Back2Beta's defaults.

## Memory and garbage collector

To change the heap size, use the instance's *Memory* settings (512 MB initial, 2048 MB max).
Generational ZGC is used because its pauses are tiny: in GC logs of the combined build, the longest ZGC pause was
0.02 ms, against 4 to 7 ms young-generation pauses with G1 (2 GB heap) and up to 21 ms with G1 at 1 GB. The game's
live data is only about 70 to 160 MB, so 2 GB max is plenty; ZGC grows and shrinks the heap on its own. Java 25 prints
"Ignoring option ZGenerational": harmless (generational is the only mode there). Java 17 uses the older,
non-generational ZGC; Java 8 has no ZGC and ignores both flags (`-XX:+IgnoreUnrecognizedVMOptions`). Prism adds `-Xms`/`-Xmx` after the
JVM arguments, so heap flags typed into the JVM arguments field are overridden.

## Quitting and your world

Back2Beta saves the player (`level.dat`) only every 60 seconds (1200 ticks); changed chunks are written a few at a
time while you play. In the original setup (Prism + LWJGL 2: Back2Beta's `MinecraftApplet` starts its own
`MinecraftNoAWT` window), **closing the window did not save the world**: the close button sets Minecraft's "running"
flag to false, and the shutdown code then calls the same unload-and-save as *Save and Quit to Title*, but its loading
screen throws `MinecraftError` when "running" is false, before anything is written (the error is swallowed). The player
position, health and inventory since the last 60-second save were lost; block changes only if their chunk hadn't been
written yet. This instance runs the *Save and Quit to Title* save first (about 150 ms), then exits.

Tested on cloned worlds (`tools/exit-test.sh`: move the player and place a block, then request a window close in the
same frame, exactly like the close button; then read `level.dat` and the region file):

| How you quit | Original (Prism, LWJGL 2) | This instance | This instance with `-Db2bperf.platform=false` |
|---|---|---|---|
| *Save and Quit to Title*, then quit | everything saved | everything saved | everything saved |
| Window close button (red X), also in fullscreen | **player/inventory since the last 60 s save lost** | everything saved (tested) | lost, like the original (tested) |
| Cmd+Q / Dock > Quit / logout (GLFW turns these into a window close) | **lost, as above** | everything saved | lost, like the original |
| Prism *Kill*, crash, power loss | lost up to 60 s | lost up to 60 s | lost up to 60 s |

The original column comes from the bytecode (`Minecraft.run` -> `d()` -> `a((World) null)` -> loading screen throws
when not running); the kill-switch run executes exactly that code and showed the same loss.

Opening the pause menu (Esc) also saves. So *Save and Quit to Title* is still the safest habit.

## Not tested on Linux

Everything above was tested on macOS (M2 MacBook Air). On Linux nothing was run; built in but untested:
the Linux natives in `patches/org.lwjgl.json`, X11 vs Wayland (`b2b.glfwPlatform`), fullscreen through
`glfwSetWindowMonitor` (monitor detection, returning to the window), raw mouse input on/off, `xdg-open` for the
texture/language pack folders, the GLFW clipboard, JInput controllers, Flatpak paths and sandboxing, the `glx` rendering
feature on Mesa/NVIDIA/AMD drivers, and HiDPI scaling. If something fails, try the kill switches one by one and send the game log.

## Troubleshooting

- **The game doesn't start and the log says "No display/monitor is available".** The screen was asleep or
  disconnected for the whole wait time. Wake it up and launch again.
- **macOS: "start with -XstartOnFirstThread".** The `FirstThreadOnMacOS` trait wasn't applied, which happens if the
  `net.back2beta.glfwlaunch` component was removed. Re-import the instance.
- **The log shows "No compatible Java version was found" or Java 8 starts.** Turn on automatic Java download (see
  Requirements) or select a Java 21.
- **Controllers aren't detected on macOS.** Give Prism (or java) *Input Monitoring* permission in System Settings >
  Privacy & Security.
