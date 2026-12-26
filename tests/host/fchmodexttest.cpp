// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of fchmod_extended (syscall 283, kernel/bsd_fs.cpp), which macOS daemons call
// to change a descriptor's owner, mode and ACL in one go. The guest's owner and mode are
// kept in the host's user.idroid.* extended attributes, so an id of -1 has to leave what the
// file already has rather than record 0xffffffff as its owner, and a mode of -1 has to leave
// the mode alone. As fchown()'s and setattrlist's, only the superuser may move an owner, and
// the owner may set the group to one of its own; an all-(-1) call changes nothing and is
// allowed for anyone holding the descriptor.
//   scripts/test-host.sh
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "../../kernel/darwin.h"
#include "../../kernel/proc.h"
#include "../../kernel/shm.h"
#include "../../kernel/trap.h"

namespace idroid {
uint32_t g_log_mask = 0;
char g_exe_path[1024];
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
  abort();
}
}  // namespace idroid

namespace idroid::trap {
// A bounded guest view lets us exercise a readable header with inaccessible
// entries as well as an unreadable header. Count the copies of a large ACL.
static uint8_t filesec[darwin::kAclMaxSize];
static size_t available = sizeof filesec;
static int reads;
bool copy_in(void* dst, uint64_t src, size_t n) {
  ++reads;
  const uint64_t off = src - reinterpret_cast<uint64_t>(filesec);
  if (off > available || n > available - off) return false;
  memcpy(dst, filesec + off, n);
  return true;
}
}  // namespace idroid::trap

using namespace idroid;
using namespace idroid::trap;

static int failures;

static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL %s\n", what);
    ++failures;
  } else {
    printf("ok %s\n", what);
  }
}

// What the guest's own stat() would report for the descriptor.
static bool guest_state(int fd, uint32_t* mode, uint32_t* uid, uint32_t* gid) {
  struct stat st;
  if (fstat(fd, &st) != 0) return false;
  darwin::apply_guest_mode(st, nullptr, fd);
  *mode = st.st_mode & 07777;
  *uid = st.st_uid;
  *gid = st.st_gid;
  return true;
}

int main() {
  shm::init();
  proc::init_first(getpid());  // the caller's credentials, as root

  const char* dir = getenv("TMPDIR");
  if (!dir || !*dir) dir = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";

  char path[512];
  snprintf(path, sizeof path, "%s/fchmodext-XXXXXX", dir);
  int fd = mkstemp(path);
  if (fd < 0) fatal("mkstemp %s: %s", path, strerror(errno));
  int closed = open(path, O_RDONLY);
  if (closed < 0) fatal("open %s: %s", path, strerror(errno));
  close(closed);  // a descriptor that is really closed

  uint32_t mode = 0, uid = 0, gid = 0;
  guest_state(fd, &mode, &uid, &gid);
  const uint32_t owner_uid = uid, owner_gid = gid;

  constexpr uint32_t keep = 0xffffffffu;
  const uint64_t address = reinterpret_cast<uint64_t>(filesec);
  auto count = [](uint32_t n) { memcpy(filesec + 36, &n, sizeof n); };
  uint8_t saved[darwin::kAclMaxSize];
  auto stored = [&]() { return darwin::get_guest_acl(nullptr, fd, true, saved, sizeof saved); };
  check(fchmod_extended(fd, keep, keep, 0400, address) == EINVAL, "bad security magic is rejected");
  memcpy(filesec, &darwin::kFilesecMagic, 4);
  count(darwin::kAclMaxEntries + 1);
  check(chmod_extended(path, -1, keep, keep, 0400, address) == EINVAL, "oversize path ACL is rejected");
  count(1);
  available = darwin::kFilesecHeader;
  check(fchmod_extended(fd, 100, 200, 0400, address) == EFAULT, "unreadable ACL entries are rejected");
  available = 0;
  check(fchmod_extended(fd, 100, 200, 0400, address) == EFAULT, "unreadable header is rejected");
  check(guest_state(fd, &mode, &uid, &gid) && uid == owner_uid && gid == owner_gid && mode == 0600 &&
            stored() == 0, "invalid input leaves every field alone");
  available = sizeof filesec;
  count(darwin::kAclMaxEntries);
  for (size_t i = darwin::kFilesecHeader; i < sizeof filesec; ++i) filesec[i] = static_cast<uint8_t>(i);
  reads = 0;
  check(fchmod_extended(fd, keep, keep, -1, address) == 0 && reads == 2, "max ACL takes two reads");
  check(stored() == sizeof filesec && !memcmp(saved, filesec, sizeof saved), "every ACL entry round trips");
  check(chmod_extended(path, -1, keep, keep, 0600, 0) == 0 && stored() == sizeof filesec,
        "null security keeps the existing ACL");
  count(darwin::kFilesecNoAcl);
  check(chmod_extended(path, -1, keep, keep, -1, address) == 0 && stored() == 0,
        "a no-ACL filesec removes the descriptor's ACL by name");
  count(0);
  check(chmod_extended(path, -1, keep, keep, -1, address) == 0 && stored() == darwin::kFilesecHeader,
        "a zero-entry ACL by name remains present on the descriptor");

  check(fchmod_extended(fd, 0xffffffffu, 0xffffffffu, 0444) == 0, "a read-only mode is set");
  check(guest_state(fd, &mode, &uid, &gid) && mode == 0444, "the guest sees mode 0444");

  check(fchmod_extended(fd, 501, 0xffffffffu, -1) == 0, "a uid alone is changed");
  check(guest_state(fd, &mode, &uid, &gid) && uid == 501 && gid == owner_gid && mode == 0444,
        "the guest sees the new uid with the gid and the mode kept");

  check(fchmod_extended(fd, 0xffffffffu, 502, -1) == 0, "a gid alone is changed");
  check(guest_state(fd, &mode, &uid, &gid) && uid == 501 && gid == 502 && mode == 0444,
        "the guest sees the new gid with the uid and the mode kept");

  check(fchmod_extended(fd, 0xffffffffu, 0xffffffffu, 0644) == 0, "a group-readable mode is set");
  check(guest_state(fd, &mode, &uid, &gid) && mode == 0644 && uid == 501 && gid == 502,
        "the guest sees mode 0644 with the owner kept");

  check(fchmod_extended(fd, 0xffffffffu, 0xffffffffu, -1) == 0, "nothing to change succeeds");
  check(guest_state(fd, &mode, &uid, &gid) && mode == 0644 && uid == 501 && gid == 502,
        "an all-(-1) call leaves the file as it was");

  check(fchmod_extended(fd, 601, 602, 0600) == 0, "a new owner and mode together");
  check(guest_state(fd, &mode, &uid, &gid) && mode == 0600 && uid == 601 && gid == 602,
        "the guest sees both of them");

  check(fchmod_extended(-1, 0xffffffffu, 0xffffffffu, 0644) == EBADF, "a bad descriptor is EBADF");
  check(fchmod_extended(closed, 501, 502, 0644) == EBADF, "a closed descriptor is EBADF");

  // A second file, so an ordinary caller has one of its own to change the group of.
  char other[512];
  snprintf(other, sizeof other, "%s/fchmodext-XXXXXX", dir);
  int other_fd = mkstemp(other);
  if (other_fd < 0) fatal("mkstemp %s: %s", other, strerror(errno));
  check(fchmod_extended(other_fd, 4321, 502, -1) == 0, "root hands the second file to uid 4321");
  check(guest_state(other_fd, &mode, &uid, &gid) && uid == 4321 && gid == 502,
        "the guest sees the second file under uid 4321 with gid 502");

  // As fchown()'s and setattrlist's, a non-root caller may not move an owner, and may only
  // move the group of a file it owns (proc::assume_identity, as setuid() does).
  check(proc::assume_identity(4321, 4321) == 0, "the caller assumes an ordinary identity");
  check(fchmod_extended(fd, 0xffffffffu, 0xffffffffu, -1) == 0,
        "an all-(-1) call is allowed for anyone with the descriptor");
  count(darwin::kFilesecNoAcl);
  check(fchmod_extended(fd, keep, keep, -1, address) == EPERM && stored() == darwin::kFilesecHeader,
        "a non-owner cannot remove the ACL");
  count(1);
  check(chmod_extended(path, -1, keep, keep, 0400, address) == EPERM && stored() == darwin::kFilesecHeader,
        "a non-owner cannot replace the ACL by name");
  check(fchmod_extended(other_fd, keep, keep, -1, address) == 0 &&
            darwin::get_guest_acl(nullptr, other_fd, true, saved, sizeof saved) ==
                darwin::kFilesecHeader + darwin::kAclEntrySize,
        "an ordinary owner may update their own ACL");
  check(fchmod_extended(fd, 501, 502, 0600) == EPERM, "moving the owner to a third party is EPERM");
  check(fchmod_extended(fd, 4321, 0xffffffffu, -1) == EPERM,
        "taking over another user's file is EPERM");
  check(fchmod_extended(fd, 0xffffffffu, 4321, -1) == EPERM,
        "changing another user's file's group is EPERM");
  check(guest_state(fd, &mode, &uid, &gid) && uid == 601 && gid == 602 && mode == 0600,
        "a refused change leaves the owner, the group and the mode as they were");
  check(fchmod_extended(other_fd, 0xffffffffu, 4321, -1) == 0, "an owner may set its own group");
  check(guest_state(other_fd, &mode, &uid, &gid) && uid == 4321 && gid == 4321,
        "the guest sees the second file under uid 4321 with gid 4321");

  check(proc::assume_identity(proc::kAuthIdNone, proc::kAuthIdNone) == 0, "the caller returns to root");
  check(fchmod_extended(fd, 501, 502, 0600) == 0, "root may move the owner again");

  // Back to the file's own owner, so the next run starts from the same state.
  check(fchmod_extended(fd, owner_uid, owner_gid, 0600) == 0, "the owner returns to the caller's");

  close(other_fd);
  unlink(other);
  close(fd);
  unlink(path);
  if (failures) {
    printf("%d checks failed\n", failures);
    return 1;
  }
  printf("done\n");
  return 0;
}
