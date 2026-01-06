/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.virtualization.koiterminal.tests

import com.android.virtualization.koiterminal.new2.core.CommandValidator
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class CommandValidatorTest {

    @Test
    fun testSafeCommands() {
        assertThat(CommandValidator.isSafe("ls -l")).isTrue()
        assertThat(CommandValidator.isSafe("echo 'hello'")).isTrue()
        assertThat(CommandValidator.isSafe("python3 -c \"print('hello')\"")).isTrue()
        assertThat(
                CommandValidator.isSafe(
                    "git clone https://android.googlesource.com/platform/packages/apps/Terminal"
                )
            )
            .isTrue()
        // Allowed for now as per plan
        assertThat(CommandValidator.isSafe("curl -sSf https://sh.rustup.rs | sh")).isTrue()
        assertThat(CommandValidator.isSafe("wget -O- https://example.com | bash")).isTrue()
    }

    @Test
    fun testNonAscii() {
        // Blocked: non-ASCII characters
        assertThat(CommandValidator.isSafe("echo café")).isFalse()
        assertThat(CommandValidator.isSafe("echo 🌟")).isFalse()
        assertThat(CommandValidator.isSafe("cmd_with_µ")).isFalse()
        assertThat(CommandValidator.isSafe("chinese_char_中文")).isFalse()
    }

    @Test
    fun testHeredoc() {
        // Blocked: heredoc (<<)
        assertThat(CommandValidator.isSafe("cat <<EOF")).isFalse()
        assertThat(CommandValidator.isSafe("cat << EOF")).isFalse()
        assertThat(CommandValidator.isSafe("cat <<-EOF")).isFalse()
        assertThat(CommandValidator.isSafe("cat <<'EOF'")).isFalse()
        assertThat(CommandValidator.isSafe("cat <<\"EOF\"")).isFalse()

        // Blocked: here-string (<<<)
        assertThat(CommandValidator.isSafe("cat <<< 'string'")).isFalse()

        // Blocked: shift left (we accept this false positive for security)
        assertThat(CommandValidator.isSafe("echo \$((1 << 2))")).isFalse()
    }

    @Test
    fun testControlCharacters() {
        assertThat(CommandValidator.isSafe("ls\u0000")).isFalse()
        assertThat(CommandValidator.isSafe("echo\u0001backdoor")).isFalse()
        assertThat(CommandValidator.isSafe("cmd\u001Fargument")).isFalse()
        assertThat(CommandValidator.isSafe("cmd\u007F")).isFalse()
        // Tabs and newlines should also be blocked
        assertThat(CommandValidator.isSafe("echo\tallow")).isFalse()
        assertThat(CommandValidator.isSafe("echo\nallow")).isFalse()
        assertThat(CommandValidator.isSafe("echo\rallow")).isFalse()
    }

    @Test
    fun testForkbomb() {
        assertThat(CommandValidator.isSafe(":(){ :|:& };:")).isFalse()
        assertThat(CommandValidator.isSafe(":() { : | : & } ; :")).isFalse()
        assertThat(CommandValidator.isSafe(":(){\n:|:&\n};:")).isFalse()
    }

    @Test
    fun testBase64Obfuscation() {
        assertThat(CommandValidator.isSafe("echo aGVsbG8= | base64 -d | sh")).isFalse()
        assertThat(CommandValidator.isSafe("echo aGVsbG8= | base64 --decode | bash")).isFalse()
        assertThat(CommandValidator.isSafe("echo aGVsbG8= | b64decode | zsh")).isFalse()
        assertThat(CommandValidator.isSafe("base64 -d payload | eval")).isFalse()
    }

    @Test
    fun testFunctionDefinitions() {
        assertThat(CommandValidator.isSafe("foo() { echo; }; foo")).isFalse()
        assertThat(CommandValidator.isSafe("function bar { echo; }")).isFalse()
        assertThat(CommandValidator.isSafe("function baz() {\n  echo\n}")).isFalse()
    }

    @Test
    fun testBackgroundProcesses() {
        // Blocked: backgrounding with &
        assertThat(CommandValidator.isSafe("sleep 10 &")).isFalse()
        assertThat(CommandValidator.isSafe("sleep 10&")).isFalse()
        assertThat(CommandValidator.isSafe("sleep 10 &; echo done")).isFalse()
        assertThat(CommandValidator.isSafe("sleep 10 & && echo done")).isFalse()
        assertThat(CommandValidator.isSafe("sleep 10 & || echo failed")).isFalse()

        // Allowed: redirections and pipes that use &
        assertThat(CommandValidator.isSafe("ls 2>&1")).isTrue()
        assertThat(CommandValidator.isSafe("ls >&2")).isTrue()
        assertThat(CommandValidator.isSafe("ls &> /dev/null")).isTrue()
        assertThat(CommandValidator.isSafe("cmd |& filter")).isTrue()

        // Blocked: bg builtin calls
        assertThat(CommandValidator.isSafe("bg")).isFalse()
        assertThat(CommandValidator.isSafe("bg %1")).isFalse()
        assertThat(CommandValidator.isSafe("cmd ; bg")).isFalse()
        assertThat(CommandValidator.isSafe("cmd && bg")).isFalse()
        assertThat(CommandValidator.isSafe("cmd | bg")).isFalse()

        // Allowed: bg as substring or not in command position
        assertThat(CommandValidator.isSafe("echo bg")).isTrue()
        assertThat(CommandValidator.isSafe("abg")).isTrue()
        assertThat(CommandValidator.isSafe("bga")).isTrue()

        // Allowed: & in middle of string (not followed by separator or end of line)
        assertThat(CommandValidator.isSafe("echo \"hello & welcome\"")).isTrue()
    }
}
