#!/bin/bash

set -ex -o pipefail

systemctl stop rpm-ostreed-automatic.timer
run0 --user droid -- systemctl --user stop secureblue-bazaar-setup.timer secureblue-bazaar-setup.service
systemctl stop brew-update.timer
systemctl stop podman-auto-update.timer
rpm-ostree cancel

# Downgrade SELinux database version to be compatible with the older kernel
sed -i 's/.*policy-version.*/policy-version = 33/g' /etc/selinux/semanage.conf # <!-- UPDATE -->
# This requires a patch to one of the custom SELinux policies
pushd /dev/shm
while ! git clone https://github.com/secureblue/secureblue.git; do sleep 5; done
cd secureblue/files/scripts/selinux/flatpakfull
cat > flatpakfull.patch << "EOF"
--- flatpakfull.te
+++ flatpakfull.te
@@ -63,7 +63,10 @@
		allow unconfined_trivalent_t flatpak_t:process2 { nnp_transition nosuid_transition };
		read_files_pattern(unconfined_trivalent_t, flatpak_bubblewrap_t, flatpak_bubblewrap_t)
		allow flatpak_bubblewrap_t unconfined_trivalent_t:fifo_file { rw_inherited_fifo_file_perms };
+	')
+		# According to documentation at
+		#     https://android.googlesource.com/platform/external/selinux/+/refs/heads/main/secilc/docs/cil_access_vector_rules.md#allowx
+		# this does not take effect when the corresponding `allow' line is not executed
		# Allow only ioctls to get terminal attributes (TCGETS, TCGETS2)
		allowxperm flatpak_bubblewrap_t unconfined_trivalent_t:fifo_file ioctl { 0x5401 0x542a };
-	')
 ')
EOF
patch flatpakfull.te -u -i flatpakfull.patch --verbose
make -f /usr/share/selinux/devel/Makefile flatpakfull.pp
semodule -v -X 300 -i ./flatpakfull.pp ./grant_systemd_flatpak_exec.cil
# semodule -B
popd

# Deploy LTS kernel. This takes hours and should happen after all other rpm-ostree operations.
# dnf copr enable kwizart/kernel-longterm-6.18 fedora-44-aarch64 # this does not work yet as of 2026 Oct.
while ! dnf copr enable kwizart/kernel-longterm-6.12 fedora-43-aarch64 -y; do sleep 5; done
while ! rpm-ostree override remove kernel{,-core,-modules,-modules-extra} $(echo "--install kernel-longterm"{,-core,-modules,-modules-extra}) --install gnome-remote-desktop; do sleep 5; done
ostree admin status
rpm-ostree status
