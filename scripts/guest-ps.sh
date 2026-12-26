#!/system/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Lists live guest processes: pid, name, CPU ticks, threads (main-thread zombies included).
# An optional exact process name is used by sample-guest.sh.
wanted=$1
for p in /proc/[0-9]*; do
  # A phone can have thousands of threads. Filter by the leader's
  # name with shell builtins before spawning any readlink processes.
  IFS= read -r name 2>/dev/null < "$p/comm" || continue
  [ -z "$wanted" ] || [ "$name" = "$wanted" ] || continue
  IFS= read -r stat 2>/dev/null < "$p/stat" || continue
  # comm is parenthesized and can contain spaces and ')'. Fields after it
  # start at 3 (state), so utime (14) and num_threads (20) are 12 and 18.
  set -- ${stat##*) }
  for t in "$p"/task/*; do
    # A dead leader has no executable. A surviving thread still does.
    if [ "$1" = Z ] && [ "$t" = "$p/task/${p##*/}" ]; then continue; fi
    exe=$(readlink "$t/exe" 2>/dev/null) || continue
    case "$exe" in
      */ikernel*|*/libikernel.so|*/"libikernel.so (deleted)")
        printf '%s %s cpu %s thr %s\n' "${p#/proc/}" "$name" "${12}" "${18}" ;;
    esac
    # Threads share their executable.
    break
  done
done
