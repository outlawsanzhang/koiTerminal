# How to build koiTerminal
> [!IMPORTANT]
> As of the Android 17 QPR2 rebase, Android Studio build has not been ported / tested, and past scripts likely fail.

Thanks to [@zhuowei](https://github.com/zhuowei), koiTerminal can now be built with Android Studio for quicker development.

The manual releases will still be built with the OS so that koiTerminal remains a soft fork of the upstream Linux Terminal app.
But automatic build artifacts will be built using the Android Studio setup by GitHub Actions (with a separate application ID + signature).

# Android Studio build
1. Install:
  - Android Platform 37.0, Build Tools 36.0.0, NDK
  - Rust
  - Rust Android targets
  - cargo-ndk
```
# Example:
cd ~/Downloads
# Android Studio
wget https://edgedl.me.gvt1.com/android/studio/ide-zips/2026.2.1.8/android-studio-rabbit1-linux.tar.gz # Link found at: https://developer.android.com/studio
tar xzf android-studio-rabbit1-linux.tar.gz
echo "Please setup [SDK Platforms > Android 17.0 (API level 37.0)] and [SDK Tools > NDK (Side by side)]"
android-studio/bin/studio
# Rust
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs > rustup.sh
sh rustup.sh
# Rust Android targets
rustup target add aarch64-linux-android x86_64-linux-android
# cargo-ndk
cargo-ndk install cargo-ndk@4.1.2
```
2. Download (or build) modified `android.jar` and set modified SDK path:
```
cd AndroidStudioProject
./tools/setup.sh
```
3. Build Rust components:
```
./tools/build_rust.sh
```
4. (optional) Build in Android Studio (Build > Generate App Bundles or APKs > Generate APKs)
5. (optional) [Build the `cidata.iso` binary blob](build/custom_vm/cidata/README.md) to replace the one in the repository at `android/TerminalApp/assets-arm64/cidata.iso`.
6. Build signed app in Android Studio (Build > Generate Signed App Bundle or APK > APK > (set up signing keys) > release)

# Building koiTerminal with the OS
### Build the OS first
The upstream app is designed to be a component of AOSP, and leverages system APIs such as `android.system.virtualmachine.VirtualMachineManager`.
Without the hidden-api jar workaround, this app can only be built with the OS build system.
This method does have the advantage of being easier to port to new Android versions.

Please follow the [GrapheneOS build guide](https://grapheneos.org/build) and build the OS.
Use the version tag that corresponds to the release tag in koiTerminal.
koiTerminal used to be built with the `husky` target and would work everywhere,
but since Android 17 QPR2 the compiler began to produce CPU instructions that crashes on earlier devices.
Currently the recommended target is the earliest model that is still receiving full device support from Google and GrapheneOS.
That would be `bluejay` until July 2027.

You do not have to build the entire OS to reach koiTerminal.
If you do a full OS build, you need a beefy machine with preferably 32GB of RAM and ~400GiB of storage
(~150GiB to download, ~100GiB to check out, ~120GiB to compile, plus any swap file you create).
On my machine that is not very beefy, compilation from scratch takes half a day.

Alternatively, when the guide instructs you to build the OS with the `m` command,
run `m VmTerminalApp` (or `m VmTerminalApp.com.android.virt` for husky and newer) instead
to build only what leads up to the Terminal app.
This may save about ~100GiB of storage and several hours of time compared to a full OS build.

Using the instructions for `Faster builds for development use only` is fine for development as we don't need to sign the OS,
but that will sign the apk with test keys, which everyone has.
To use your own signature, also run `m otatools-package` to build signing tools. <!-- Is this needed? -->

### Tips for building
1. For the correct version of Node.js, you can use [nvm](https://github.com/nvm-sh/nvm).
2. Yarn can be installed from Node.js: `npm install -g yarn`
3. You may need to manually rename the factory image download: `mv vendor/adevtool/dl/<image>.zip.tmp vendor/adevtool/dl/<image>.zip`
4. You may need `git config --global fetch.fsck.badTimezone ignore`
5. Although `repo` is robust to network failures, it is not robust to running out of storage on your drive.

### Tips for building in Whonix
1. Somehow it needs `git config --global core.symlinks true`
2. Ignore the issue with git rev-parse broken in .mk.
    Add `torsocks_bin=/usr/bin/torsocks` to the `git` line in `vendor/google_devices/$DEVICE/adevtool-version-check.mk`
    To figure out what the issue is, you will ned to run the wrapped command yourself to show all of stdout.
3. For the spike of memory usage, you can use a swap file: `# swapon ~/swap.tmp`
4. If you get 403, 404, 429, 503, etc. HTTP responses, switch routes, then retry, retry, and retry again.

### Build koiTerminal
Please finish building the whole OS before following the rest of this guide.

After building the OS, change the Virtualization package to this repo:
```
cd packages/modules/Virtualization
git remote add koiterminal https://github.com/outlawsanzhang/koiTerminal.git
git fetch koiterminal
git checkout koiterminal
cd ../../..
```

:gift: NEW: Then, the following changes are needed for a few rust dependencies:
```
pushd external/rust/android-crates-io/crates/
# Add fast-socks5 crate, and sync over (cargo_embargo generated) Android.bp. The commit bae2fc0 was used. Maybe acb8476 (v1.0.0) is more appropriate?
git clone https://github.com/dizda/fast-socks5.git
ln -s ../../../../../packages/modules/Virtualization/android/forwarder_host/fs5-Android-bp fast-socks5/Android.bp
popd
```

Then, you can optionally [build the `cidata.iso` binary blob](build/custom_vm/cidata/README.md) to replace the one in the repository at `android/TerminalApp/assets-arm64/cidata.iso`.

Then, build the Terminal app / OS again. This should be a lot quicker than the first time.
When it completes, the app should be produced at `out/target/product/$DEVICE/apex/com.android.virt/priv-app/VmTerminalApp@*/VmTerminalApp.apk`.

### Sign the build
Using the test key means anyone can update your app into anything else.
It is best to sign the apk with your own key.

First, generate your keystore if you do not have one.
```
DEVICE=... # fill your device here
CN=... # fill your name here
keytool -genkeypair -alias VmTerminalApp -keyalg RSA -keysize 4096 -validity 10000 -keystore keys/$DEVICE/vm-app-signing.jks -dname "CN=$CN"
```
You can sign the app with apksigner:
```
DEVICE=... # fill your device here
RELEASE_OUT=releases/$BUILD_NUMBER/release-$DEVICE-$BUILD_NUMBER

rm -rf $RELEASE_OUT
mkdir -p $RELEASE_OUT

cp out/target/product/$DEVICE/apex/com.android.virt/priv-app/VmTerminalApp@*/VmTerminalApp.apk $RELEASE_OUT/VmTerminalApp.apk
out_adevtool_deps/host/linux-x86/bin/apksigner sign --ks keys/$DEVICE/vm-app-signing.jks $RELEASE_OUT/VmTerminalApp.apk
```

