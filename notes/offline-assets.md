# Offline assets

The APK ships everything; nothing is downloaded at runtime.

| Asset | Size | What it is |
| --- | --- | --- |
| `assets/prefix.zip` | 8 MB | Termux bootstrap subset (bash, coreutils, tar, gzip, xkb data, xeyes for smoke tests) — extracted and prefix-rewritten to `/data/data/linux.desk` on first launch |
| `assets/rootfs.bin` | 345 MB (a gzipped tar despite the name) | Debian bookworm arm64 + XFCE 4.18 + xfconf + dbus + Noto CJK + zh_CN locale, tarred with `/root/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml` preseeded so the first launch is already at 2x scaling |
| `assets/tawcroot` | 114 KB | static fake-chroot runtime (from TAWC, MIT) |

Both archives are gitignored (`notes/offline-assets.md` says how to rebuild them).

## Rebuilding `rootfs.tar.gz`

Built on-device from the bundled prefix, no root:

```sh
# 1. need an arm64 Debian base; debootstrap does this natively on arm64
tawcroot -r <ubuntu-base> -- /bin/sh -c 'apt-get install -y debootstrap'
tawcroot -r <ubuntu-base> -- /bin/sh -c \
  'debootstrap --variant=minbase --arch=arm64 bookworm /deb http://deb.debian.org/debian'

# 2. XFCE inside it (install *with* Recommends: xfconf lives there)
tawcroot -r <deb> -- /bin/sh -c \
  'apt-get update && apt-get install -y xfce4 xfce4-terminal xfconf dbus \
       dbus-x11 fonts-noto-cjk locales x11-utils && apt-get clean \
   && locale-gen zh_CN.UTF-8'

# 3. 2x UI scaling from the first start
mkdir -p <deb>/root/.config/xfce4/xfconf/xfce-perchannel-xml
printf '<?xml ...?>\n<channel name="xsettings" version="1.0">\n  <property name="Gdk/WindowScalingFactor" type="int" value="2"/>\n</channel>\n' \
  > <deb>/root/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml

# 4. prune and pack
rm -rf <deb>/usr/share/{doc,man,locale}/* <deb>/var/lib/apt/lists/* <deb>/var/cache/apt/* <deb>/var/log/*
tar -C <deb> -czf app/src/main/assets/rootfs.bin --exclude=./proc --exclude=./sys --exclude=./dev .
```

`assets/prefix.zip` is the bootstrap subset packed by the same closure walk used
earlier (bins + their `NEEDED` libs + `share/xkeyboard-config-2` + a `bin/sh`
symlink). It must contain `tar` and `gzip`: the app extracts the rootfs with
them.

## Why `rootfs.bin` and not `rootfs.tar.gz`

aapt2 special-cases a `.gz` asset: it decompresses it and stores it under the
name without the suffix (`assets/rootfs.tar`, 957 MB), so
`assets.open("rootfs.tar.gz")` throws `FileNotFoundException` while the APK
looks fine. A neutral name keeps the archive byte-identical; the app streams it
into `tar -xz` on stdin, so the extension does not matter.

## Build note

`compressDebugAssets` needs a bigger heap for the 345 MB asset:
`./gradlew :app:assembleDebug -Dorg.gradle.jvmargs=-Xmx3g`. `androidResources {
noCompress += listOf("gz", "zip") }` is already set so the archive is not
re-compressed.
