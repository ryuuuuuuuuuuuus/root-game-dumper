# Root Game Dumper

A game dumper with a small floating panel for rooted Android phones. It is one shell script, so there is no APK to install.

It only reads: it never writes to the game's memory, and it has no anti-cheat bypass or hiding.

## Requirements

- A rooted phone (Magisk, KernelSU or APatch)
- Built against the Android 17 framework; other Android versions are untested
- 64-bit (arm64) games for library dumps and offsets; 32-bit games support the memory dump only

## Run

Copy `panel.sh` to your phone, then:

```sh
su -c 'sh /sdcard/Download/panel.sh'        # show the panel
su -c 'sh /sdcard/Download/panel.sh stop'   # force close
```

Set the panel size with `PANEL_SIZE` (50 to 150, default 75).

Pick a running game under **Games**, then use **Dump**. Results are saved in `/sdcard/Download/Dumps`.

| Button | What it saves |
|--------|---------------|
| Auto dump | The files that suit the game's engine |
| Libraries | Selected native libraries, or all of them |
| Unity metadata | `global-metadata.dat` |
| Memory, Memory map | Readable memory, or only the map of it |
| Offsets only | `offsets.txt` |
| Key offsets | `key_offsets.txt`: player, aim and weapon names |
| Copy APK files | The installed APKs |
| Files > Compare dumps | `changes.txt`: offsets that changed between game versions |

## Offsets support

- **Unity IL2CPP:** metadata versions 27, 29, 31, 38 and 39
- **Native games:** exported symbols only
- **Unity Mono:** no offsets; Auto dump saves the DLLs

## Safety

- Read `panel.sh` before you run it as root. The long block in it is the compiled code from `src/`, and `build.sh` rebuilds it.
- The code it runs is kept in `/data/adb/fpanel`, which only root can change.
- Dumps in `/sdcard/Download` can be read by other apps with storage access. A memory dump may contain private data such as login tokens, so do not share it.

## Use it responsibly

Use it on your own games, for single-player modding, or to learn how an engine is laid out. Dumping an online game can break its rules and get your account banned. Only share files you have the right to share.

## Build and test

`build.sh` needs a JDK and four environment variables, described at the top of the script.

```sh
sh build.sh
python3 test/test_dumper.py   # Linux, gcc and a JDK
python3 test/test_panel_sh.py # Linux, as root
sh test/ui/run.sh             # Linux, as root, with gcc, a JDK and Maven
```

## License

MIT

## Credits

Built with Claude (Anthropic).
