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

## Hard links cannot exist in the image (`tawcroot:link:`)

Android's SELinux denies `link()` to `untrusted_app`, so **no** process of ours --
not Termux, not the app, not a program running inside tawcroot -- can create a
hard link. Anything that needs one (tar unpacking a `.deb`, `dpkg -i`) fails with
`Cannot hard link to '...': Permission denied`.

The image was packed from a tree that hit this, so 64 files were placeholder
symlinks pointing at `tawcroot:link:<inode>` (the target string is lost, the file
content was never written). One of them, `/usr/bin/perl`, broke the whole
package manager: debconf's frontend is a perl script, so every postinst that
sources debconf exited 127, and `dpkg --configure -a` then failed for
`code`, `openssh-client`, `sshfs`, `kdeconnect`, `debconf` and `man-db`.

Detect with:

```sh
find / -xdev -lname 'tawcroot:link:*'
```

Repair, given the package versions recorded in `/var/lib/dpkg/status`:

```sh
mkdir -p /tmp/fix && cd /tmp/fix
apt-get download perl-base gzip unzip libgl1-mesa-dri   # only downloads, needs no dpkg
for d in *.deb; do
  mkdir -p "x/$d"
  dpkg-deb --fsys-tarfile "$d" | tar -x --hard-dereference -C "x/$d"   # dereference!
done
```

`--hard-dereference` is the point: it writes the shared content once per name
instead of trying to link. Debian's 48 Mesa `*_dri.so` are all hard links to one
24 MB gallium binary, so restoring every name would cost ~1 GB; keep `swrast`
(and symlink `kms_swrast` to it) and drop the hardware drivers this guest cannot
reach anyway. Restore `perl` + `perl5.36.0`/`unzip` + `zipinfo` as
file + symlink pairs, then `dpkg --configure -a`.

Repaired 2025-12-01 with perl-base 5.36.0-7+deb12u3, gzip 1.12-1, unzip 6.0-28
and libgl1-mesa-dri 22.3.6-1+deb12u2: `perl -v`, `gunzip --version`, `unzip -v`,
`zipinfo -h` and `/usr/share/debconf/frontend` all run, `dpkg --audit` is clean,
0 dangling links remain. `ROOTFS_VERSION` was deliberately **not** bumped, since
re-extracting wipes the guest packages an existing install has; the running
device is repaired in place instead.

Corollary: `apt install` of a package that ships hard links still fails inside the
guest. Nothing can be done about that from here -- it is the same SELinux rule.
