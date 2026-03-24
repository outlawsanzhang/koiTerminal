#!/bin/bash

set -ex -o pipefail

systemctl stop rpm-ostreed-automatic.timer
run0 --user droid -- systemctl --user stop secureblue-bazaar-setup.timer secureblue-bazaar-setup.service
systemctl stop brew-update.timer
systemctl stop podman-auto-update.timer
rpm-ostree cancel

