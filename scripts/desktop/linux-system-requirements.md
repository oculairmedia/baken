# Linux desktop system requirements

The Linux desktop AppImage and native build use system GTK3 and, for Nucleus
WebView, WebKitGTK 4.1, JavaScriptCoreGTK 4.1, and libsoup 3. These libraries
are not bundled in the AppImage. On Ubuntu 22.04, install them with:

```sh
sudo apt-get update
sudo apt-get install libgtk-3-0 libwebkit2gtk-4.1-0 libjavascriptcoregtk-4.1-0 libsoup-3.0-0
```

Other distributions need the corresponding runtime libraries and compatible
SONAMEs. WebView powers desktop plugin views and browser panes. Linux desktop
release verification installs these host libraries and checks every shipped ELF
with `ldd`; it does not exempt WebView's dependencies.
