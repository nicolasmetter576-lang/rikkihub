package me.rerere.rikkihub.data.privilege

import java.io.File

internal const val ASSISTIVE_WATCHDOG_WAKE = "me.rerere.rikkihub.action.ASSISTIVE_WATCHDOG_WAKE"

internal class AssistiveWatchdog(
    private val pkg: String,
    private val userId: Int,
    private val uid: Int,
    private val controlFile: File,
) {
    private val marker = "rikkihub_assistive_wd:$pkg:$userId"
    // Keep root-owned PID and lock files in /data/local/tmp (SELinux shell_data_file), guarded 0700 by uid 0.
    private val directory = "/data/local/tmp/.rikkihub-wd-$pkg-$userId"

    fun isRunning(shell: PrivilegeService.RootShell): Boolean? =
        shell.run(inspection + "if watchdog_pid; then echo running; else echo stopped; fi\n)")?.contains("running")

    fun sync(shell: PrivilegeService.RootShell, token: String?): Boolean? {
        val action = if (token == null) $$"""
            if watchdog_pid; then
                kill -KILL "$pid" || exit 1
            fi
            echo stopped
        """.trimIndent() else $$"""
            if watchdog_pid; then
                if [ "$owner" = $${quote(token)} ]; then
                    echo running
                    exit 0
                fi
                kill -KILL "$pid" || exit 1
            fi
            umask 077
            if [ -L "$dir" ] || { [ -e "$dir" ] && [ "$(stat -c %u "$dir" 2>/dev/null)" != "$(id -u)" ]; }; then
                rm -rf "$dir" || exit 1
            fi
            mkdir -p "$dir" || exit 1
            chmod 700 "$dir" 2>/dev/null || true
            exec 9>"$dir/lock" || exit 1
            flock -n 9 || { sleep 0.05; flock -n 9 || exit 1; }
            nohup /system/bin/sh -c $${quote(worker)} $${quote(marker)} $${quote(token)} \
                </dev/null >/dev/null 2>&1 &
            pid=$!
            printf '%s %s\n' "$pid" $${quote(token)} > "$dir/pid.tmp" &&
                mv -f "$dir/pid.tmp" "$dir/pid" || exit 1
            for delay in 1 2 3 4 5; do
                if watchdog_pid; then
                    echo running
                    exit 0
                fi
                sleep 0.05
            done
            exit 1
        """.trimIndent()
        return shell.run("$inspection$action\n)")?.contains("running")
    }

    private val inspection = $$"""
        (
        PATH=/system/bin:/system/xbin
        dir=$${quote(directory)}
        watchdog_pid() {
            pid=
            owner=
            read -r pid owner 2>/dev/null < "$dir/pid" || return 1
            case "$pid" in ''|*[!0-9]*|0|1) return 1 ;; esac
            case "$owner" in ''|*[!a-f0-9-]*) return 1 ;; esac
            cmdline=$(tr '\000' '\n' 2>/dev/null < "/proc/$pid/cmdline") || return 1
            expected=$(printf '%s\n%s' $${quote(marker)} "$owner")
            case "$cmdline" in *"$expected") return 0 ;; *) return 1 ;; esac
        }

    """.trimIndent() + "\n"

    private val worker = $$"""
        exec 9>&-
        PATH=/system/bin:/system/xbin
        dir=$${quote(directory)}
        proc=/proc
        permit() {
            grep -Fq "\"watchdogToken\":\"$1\"" $${quote(controlFile.absolutePath)}
        }
        package_running_allowed() {
            dumpsys package $${quote(pkg)} | awk -v user=$${quote("$userId:")} '
                $1 == "User" && $2 == user && /[[:space:]]stopped=false([[:space:]]|$)/ { allowed=1 }
                END { exit !allowed }
            '
        }
        app_running() {
            for app_pid in $(pidof $${quote(pkg)}); do
                if awk -v uid=$$uid '$1 == "Uid:" && $2 == uid { found=1 } END { exit !found }' \
                    "$proc/$app_pid/status" 2>/dev/null; then
                    if read -r stat_line < "$proc/$app_pid/stat" 2>/dev/null; then
                        rest=${stat_line##*) }
                        if [ "${rest%% *}" != "Z" ]; then
                            return 0
                        fi
                    else
                        return 0
                    fi
                fi
            done
            return 1
        }
        token=$1
        while permit "$token"; do
            if ! app_running; then
                package_running_allowed || exit 0
                # Save the rolling budget outside the process so a restart does not reset it.
                read -r uptime rest < /proc/uptime || exit 0
                now=${uptime%%.*}
                recent=
                count=0
                for attempt in $(cat "$dir/attempts" 2>/dev/null); do
                    if [ "$attempt" -le "$now" ] && [ "$((now - attempt))" -lt 300 ]; then
                        recent="$recent $attempt"
                        count=$((count + 1))
                    fi
                done
                [ "$count" -lt 3 ] || exit 0
                permit "$token" || exit 0
                printf '%s %s\n' "$recent" "$now" > "$dir/attempts" || exit 0
                permit "$token" || exit 0
                am broadcast --user $$userId --receiver-foreground -n $${quote("$pkg/me.rerere.rikkihub.ui.floating.assistive.AssistiveWatchdogReceiver")} \
                    -a $${quote(ASSISTIVE_WATCHDOG_WAKE)} --es watchdog_token "$token" >/dev/null 2>&1
            fi
            sleep 30
        done
    """.trimIndent()

    private fun quote(text: String) = "'${text.replace("'", "'\"'\"'")}'"
}
