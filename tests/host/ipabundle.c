// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the guest's staged-file check with the same images as the CLI.
#include "../../guest/installer/ipa_bundle.h"

int main(int argc, char **argv) {
  if (argc != 3) return 1;
  struct IpaProblem problem;
  enum IpaIssue issue = ipaBundle(argv[1], argv[2], (27u << 16) | (2u << 8) | 1, &problem);
  if (issue == IPA_OK) return 0;
  fprintf(stderr, "%s -> %s (issue %d)\n", problem.owner, problem.library, issue);
  if (issue == IPA_LIBRARY) return 3;
  if (issue == IPA_ARCH || issue == IPA_NEWER || issue == IPA_PLATFORM) return 4;
  if (issue == IPA_ENCRYPTED) return 2;
  return 1;
}
