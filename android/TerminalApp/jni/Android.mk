# LICENSE: Apache 2.0 (c) Termux developers. See: https://github.com/termux/termux-app/blob/master/LICENSE.md
LOCAL_PATH:= $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE:= libtermux
LOCAL_SRC_FILES:= termux.c
include $(BUILD_SHARED_LIBRARY)
