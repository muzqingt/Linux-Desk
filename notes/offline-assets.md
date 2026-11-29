# Offline assets

The APK ships everything; nothing is downloaded at runtime.

| Asset | Size | What it is |
| --- | --- | --- |
| `assets/prefix.zip` | 8 MB | Termux bootstrap subset (bash, coreutils, tar, gzip, xkb data, xeyes for smoke tests) — extracted and prefix-rewritten to `/data/data/linux.desk` on first launch |
| `assets/rootfs.bin` | 443 MB (a gzipped tar despite the name) | Debian bookworm arm64 + XFCE 4.18 (Chinese UI) + Firefox ESR + zh-CN language pack + xfconf + dbus + Noto CJK, tarred with `/root/.config/xfce4/xfconf/xfce-perchannel-xml/{xsettings,xfwm4}.xml` preseeded so the first launch is already at 2x scaling with edge tiling on |
| `assets/tawcroot` | 114 KB | static fake-chroot runtime (from TAWC, MIT) |

Both archives are gitignored (`notes/offline-assets.md` says how to rebuild them).

## Rebuilding `rootfs.tar.gz`

Built on-device from the bundled prefix, no root:

```sh
# 1. need an arm64 Debian base; debootstrap does this natively on arm64
tawcroot -r <ubuntu-base> -- /bin/sh -c 'apt-get install -y debootstrap'
tawcroot -r <ubuntu-base> -- /bin/sh -c \
  'debootstrap --variant=minbase --arch=arm64 bookworm /deb http://deb.debian.org/debian'

# 2. XFCE + Firefox ESR inside it (install *with* Recommends: xfconf lives there)
tawcroot -r <deb> -- /bin/sh -c \
  'apt-get update && apt-get install -y xfce4 xfce4-terminal xfconf dbus \
       dbus-x11 fonts-noto-cjk locales x11-utils \
       firefox-esr firefox-esr-l10n-zh-cn && apt-get clean'

# 3. Chinese desktop. Two traps here:
#    * debootstrap leaves every locale commented out in /etc/locale.gen, so
#      'locale-gen zh_CN.UTF-8' generates nothing but C.utf8;
#    * locale-gen builds /usr/lib/locale/locale-archive, and tawcroot writes
#      that file as a dangling 'tawcroot:link:<inode>' symlink, so the locale
#      data silently never lands in the image.
#    Use the directory form instead (glibc falls back to /usr/lib/locale/<x>).
tawcroot -r <deb> -- /bin/sh -c '\''rm -f /usr/lib/locale/locale-archive
    localedef -i zh_CN -f UTF-8 /usr/lib/locale/zh_CN.utf8'\''
printf 'LANG=zh_CN.UTF-8\nLANGUAGE=zh_CN:zh\n' > <deb>/etc/default/locale
# Guest.env() sets the same LANG/LANGUAGE for the session.
#
# Translations: XFCE keeps them in the -data/-common packages (thunar-data,
# libgtk-3-common, libxfce4ui-common, ...), so reinstalling only the binaries
# leaves the UI English. Find every package whose file list mentions a locale
# file that is missing, and reinstall those:
#   for p in $(dpkg-query -W -f='${Package}\n'); do
#     for f in $(dpkg -L $p | grep ^/usr/share/locale/); do
#       [ -e $f ] || { echo $p; break; }; done; done | xargs apt-get install -y --reinstall

# 4. 2x UI scaling and edge tiling from the first start
mkdir -p <deb>/root/.config/xfce4/xfconf/xfce-perchannel-xml
printf '<?xml ...?>\n<channel name="xsettings" version="1.0">\n  <property name="Gdk/WindowScalingFactor" type="int" value="2"/>\n</channel>\n' \
  > <deb>/root/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml
cat > <deb>/root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="tile_on_move" type="bool" value="true"/>
    <property name="snap_to_border" type="bool" value="true"/>
    <property name="snap_to_windows" type="bool" value="true"/>
    <property name="wrap_windows" type="bool" value="true"/>
  </property>
</channel>
XML

# 5. prune and pack. Keep zh_* under /usr/share/locale: the XFCE .mo files live
#    there and the UI is Chinese, but dropping the other languages saves ~40 MB.
rm -rf <deb>/usr/share/{doc,man}/* <deb>/var/lib/apt/lists/* <deb>/var/cache/apt/* <deb>/var/log/*
find <deb>/usr/share/locale -mindepth 1 -maxdepth 1 ! -name 'zh*' ! -name locale.alias -exec rm -rf {} +
tar -C <deb> -czf app/src/main/assets/rootfs.bin --exclude=./proc --exclude=./sys --exclude=./dev .
```

Reinstalling the XFCE packages with `--reinstall` is what restores
`/usr/share/locale` after an earlier pack pruned it; without that the UI falls
back to English even though `LANG=zh_CN.UTF-8` is set.

## `tawcroot:link:` symlinks are broken

An older tawcroot encoded symlinks as `tawcroot:link:<inode>` text. Those are
dangling once the image is tarred: `perl`, `gunzip`, `uncompress` and the Mesa
`*_dri.so` links were all dead, which in turn broke `dpkg`/`debconf` (their
scripts start with `#!/usr/bin/perl`) — `apt` then failed with
`exec: /usr/share/debconf/frontend: not found`.

Repair, inside the rootfs: delete every such link, then `dpkg --unpack` the
replacement .debs (`apt-get update` first, and `perl-base` before anything that
runs a postinst). dpkg itself cannot repair them — its backup step is a
`link()` on the old path, which follows the dangling symlink and fails with
`unable to make backup symlink ... Operation not permitted`.

**Bump `ROOTFS_VERSION` in `MainActivity` whenever `rootfs.bin` changes.** An
installed copy is extracted once and then stamped, so without a bump existing
installations keep the old image forever.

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
