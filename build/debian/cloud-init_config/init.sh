#!/bin/bash

set -ex

SCRIPT_PATH=$(readlink -f -- "${0}")
SCRIPT_DIR=$(dirname -- ${SCRIPT_PATH});

LOCALDEBS="${SCRIPT_DIR}/localdebs"
LOCALFILES="${SCRIPT_DIR}/root_files"

install_localdebs() {
	if [ -d "$LOCALDEBS" ]; then
		find "$LOCALDEBS" -name "*.deb" -print0 | xargs -0 -r dpkg -i
	fi
}

_copy_files() {
	cp -vR "${LOCALFILES}"/* /
	sed -i -e "s;agetty -o ';agetty --autologin droid -o '-f ;g" /usr/lib/systemd/system/serial-getty@.service # auto login
	mkdir -p /mnt/internal
	ln -s /dev/vda3 /mnt/internal/ca.crt
}

_restart_services() {
	CONFIG_CHANGED_SERVICES=(
		attach-cidata.service
		backup_mount.service

		ttyd_uds.service
		ttyd_vsock_bridge.path
		linux_vm_manager.service
	)
	systemctl enable --now "${CONFIG_CHANGED_SERVICES[@]}"
}

apply_avf_configs() {
	_copy_files
	chown -R droid:users /home/droid
	_restart_services
	systemctl --global enable sommelier.service
}

setup_url_forwarder() {
	# Register as the default desktop application for web URLs.
	xdg-mime default url_forwarder.desktop x-scheme-handler/http x-scheme-handler/https

	# Register as a system-wide browser alternative.
	chmod +x /usr/bin/url_forwarder_wrapper
	update-alternatives --install /usr/bin/x-www-browser x-www-browser /usr/bin/url_forwarder_wrapper 200
	update-alternatives --install /usr/bin/www-browser www-browser /usr/bin/url_forwarder_wrapper 200
	update-alternatives --install /usr/bin/gnome-www-browser gnome-www-browser /usr/bin/url_forwarder_wrapper 200
}

install_localdebs
apply_avf_configs
setup_url_forwarder
sync
