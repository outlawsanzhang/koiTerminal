# Running Description to Code (DTC) Yaml Tests Manually

This directory contains DTC (Description to Code) test scenario YAML files for verifying the koiTerminalApp installation, UI configurations, and lifecycle constraints.

Follow these steps to build the runner and execute these tests manually on a connected target device.

---

## 1. Build the DTC Executor in google3 Workspace

First, navigate to your google3 workspace and compile the DTC execution binary.

```bash
# Navigate to your google3 client workspace root
cd /google/src/cloud/$USER/<your_google3_workspace>/google3

# Build the interactive executor tool
blaze build //wireless/android/pixel/testtools/ml_test_agent/task_to_script/interactive_runner:yaml_executor_bin
```

## 2. Navigate to DTC Test Directory in Android Tree

To resolve relative preconditions (such as `preconditions.yaml`) correctly, you must change your working directory to this test folder before running the runner.

```bash
cd $ANDROID_BUILD_TOP/packages/modules/Virtualization/android/TerminalApp/tests/dtc
```

## 3. Execute the YAML Test Scenario

Invoke the compiled execution binary absolute path, targeting your active device serial (e.g. `localhost:34953` or hardware serial) and specify the YAML file.

```bash
/google/src/cloud/$USER/<your_google3_workspace>/google3/blaze-bin/wireless/android/pixel/testtools/ml_test_agent/task_to_script/interactive_runner/yaml_executor_bin \
  --adb_serials=<your_device_serial_or_port> \
  --yaml_filepath=<YAML_filename_to_execute> \
  --save_execution_to=/tmp/<result_folder_name>
```

### Examples

*   **TC001: Initial Installation over Wi-Fi**
    ```bash
    /google/src/cloud/$USER/<your_google3_workspace>/google3/blaze-bin/wireless/android/pixel/testtools/ml_test_agent/task_to_script/interactive_runner/yaml_executor_bin \
      --adb_serials=localhost:34953 \
      --yaml_filepath=tc001_initial_install_wifi.yaml \
      --save_execution_to=/tmp/dtc_exec_tc001
    ```

*   **TC001a: System Settings Toggle**
    ```bash
    /google/src/cloud/$USER/<your_google3_workspace>/google3/blaze-bin/wireless/android/pixel/testtools/ml_test_agent/task_to_script/interactive_runner/yaml_executor_bin \
      --adb_serials=localhost:34953 \
      --yaml_filepath=tc001a_system_settings_toggle.yaml \
      --save_execution_to=/tmp/dtc_exec_tc001a
    ```

## 4. Review Execution Results

Once execution completes, open the HTML report to review step-by-step UI actions, screenshots, and assertions:

```bash
google-chrome /tmp/<result_folder_name>/execution_overview.html
```
