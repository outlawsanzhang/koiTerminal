# Building `cidata.iso`

The build script is at `build/custom_vm/cidata/.build-me.sh`. It requires:

- `linux_vm_manager` binary. This is built according to its [README.md](guest/linux_vm_manager/README.md).
- `tun2proxy-bin` binary. This is an external dependencies that can be built according to its repository:
```
git clone https://github.com/tun2proxy/tun2proxy.git
cd tun2proxy
cargo build --color=always --target aarch64-unknown-linux-gnu --release --verbose
ls target/aarch64-unknown-linux-gnu/release/tun2proxy-bin
```

After putting them in `build/custom_vm/cidata/root_files/usr/local/bin/`, the build script can run.
The resulting `cidata.iso` should be placed at `android/TerminalApp/assets-arm64/cidata.iso` before building the app.
