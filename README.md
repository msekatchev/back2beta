# back2beta

A performance overhaul for **[Back2Beta 1.7.9](https://www.minecraftforum.net/forums/mapping-and-modding-java-edition/minecraft-mods/3150500-back2beta-1-7-9-mod-for-beta-1-7-3)** by **SamMaddie**, a Minecraft Beta 1.7.3 mod. All credit for Back2Beta goes to SamMaddie. This repo ships no Back2Beta or Mojang code: you bring your own Back2Beta download and the build script does the rest.

Your existing singleplayer saves stay compatible: no world-format changes, and generated terrain is byte-identical to the original.

## What changed

- **Terrain drawn from GPU buffers instead of OpenGL display lists.** This is about 2.5× the FPS, and it removes the macOS driver path that caused crashes.
- **LWJGL 3 / GLFW on Java 21** instead of LWJGL 2 and an AWT applet. You get native Retina, a native window on macOS and Linux, and a working clipboard.
- **Terrain generation runs on background threads**, so there's no stutter when you explore new land.
- **A faster chunk lookup table and a precise frame limiter.**
- **The world is saved when you close the window** (the original could lose up to 60 s).

On an M2 MacBook Air, capped at 120 FPS: 120 FPS steady with no frames over 50 ms, compared with about 64–72 FPS and regular hitches before. Uncapped it runs at about 300–370 FPS.

## Use

```
./build.sh path/to/Back2Beta_1.7.9.zip
```

Then in Prism Launcher choose **Add Instance > Import > `out/Back2Beta-1.7.9-Turbo.zip`** and copy your worlds into it. See [DETAILS.md](DETAILS.md) for requirements, Linux notes, kill switches and troubleshooting. Tested on macOS. Linux is supported but untested.

## License

[MIT](LICENSE), for the code in this repository only. Back2Beta and Minecraft belong to their respective owners.
