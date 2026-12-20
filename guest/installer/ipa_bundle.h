// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "ipa_image.h"
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

// Check the required, bundle-local part of the launch graph before replacing
// anything. System images, weak imports, dlopen and unresolved search paths
// remain dyld's responsibility. Never map two images at once.
struct IpaProblem {
  char owner[96], library[96];
  uint32_t audio;
};

struct IpaNames {
  char **items;
  size_t count, capacity;
};

struct IpaNode {
  char *path;
  struct IpaNode *parent;
  struct IpaNames paths, loads;
  uint32_t audio;
};

static inline void ipaFreeNames(struct IpaNames *list) {
  for (size_t i = 0; i < list->count; ++i) free(list->items[i]);
  free(list->items);
  *list = (struct IpaNames){0};
}

static inline bool ipaCollect(void *context, const char *name, bool runPath) {
  struct IpaNode *node = (struct IpaNode *)context;
  if (!runPath && name[0] != '@') {
    // Only report known framework names. Never retain arbitrary paths
    // from the IPA. Bit order matches IpaPreflight.AUDIO.
    static const char *const frameworks[] = {
        "AVFAudio", "AudioToolbox", "AudioUnit", "CoreAudio", "CoreMIDI", "AVFoundation"};
    const char *leaf = strrchr(name, '/');
    if (leaf && !strncmp(name, "/System/Library/Frameworks/", 27)) {
      for (unsigned i = 0; i < sizeof frameworks / sizeof *frameworks; ++i)
        if (!strcmp(leaf + 1, frameworks[i])) node->audio |= 1u << i;
    }
    return true;
  }
  struct IpaNames *list = runPath ? &node->paths : &node->loads;
  if (list->count >= (runPath ? 128u : 4096u)) return false;
  if (list->count == list->capacity) {
    size_t cap = list->capacity ? list->capacity * 2 : 8;
    char **items = (char **)realloc(list->items, cap * sizeof(*items));
    if (!items) return false;
    list->items = items;
    list->capacity = cap;
  }
  if (!(list->items[list->count] = strdup(name))) return false;
  ++list->count;
  return true;
}

static inline enum IpaIssue ipaReadNode(struct IpaNode *node, uint32_t os) {
  int fd = open(node->path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
  if (fd < 0) return IPA_LIBRARY;
  struct stat st;
  enum IpaIssue issue = IPA_LIBRARY;
  if (!fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_size > 0) {
    void *data = mmap(NULL, st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    if (data == MAP_FAILED) issue = IPA_LIMIT;
    else {
      issue = ipaImage((const uint8_t *)data, st.st_size, os, node->parent ? IPA_DYLIB : IPA_EXECUTABLE,
                       ipaCollect, node);
      if (issue == IPA_LIBRARY) issue = IPA_LIMIT; // callback allocation or count
      munmap(data, st.st_size);
    }
  }
  close(fd);
  return issue;
}

static inline bool ipaInside(const char *root, const char *file) {
  size_t n = strlen(root);
  return !strncmp(root, file, n) && file[n] == '/';
}

// Return 1 for an existing local candidate, 0 for a definite miss and -1
// where the path may resolve outside the bundle. Expand relative to the image
// declaring the run path, which may be an ancestor of the importing library.
static inline int ipaCandidate(const char *root, const char *executable, const char *loader,
                               const char *base,
                               const char *suffix, char *resolved) {
  size_t n;
  if (!strncmp(base, "@executable_path", 16) && (!base[16] || base[16] == '/')) {
    // An extension runs from PlugIns/*.appex. The app remains the
    // containment boundary for shared frameworks in ../../Frameworks.
    loader = executable;
    n = (size_t)(strrchr(loader, '/') - loader);
    base += 16;
  } else if (!strncmp(base, "@loader_path", 12) && (!base[12] || base[12] == '/')) {
    n = (size_t)(strrchr(loader, '/') - loader);
    base += 12;
  } else return -1;
  char path[PATH_MAX];
  int len = snprintf(path, sizeof path, "%.*s%s%s", (int)n, loader, base, suffix);
  if (len < 0 || (size_t)len >= sizeof path) return -1;
  if (!realpath(path, resolved)) return strstr(path, "/../") ? -1 : 0;
  return ipaInside(root, resolved) ? 1 : -1;
}

static inline int ipaResolveLoad(const char *root, const char *executable,
                                const struct IpaNode *node, const char *load,
                                char *resolved, unsigned *remaining) {
  if (strncmp(load, "@rpath/", 7)) {
    if (!*remaining) return -2;
    --*remaining;
    return ipaCandidate(root, executable, node->path, load, "", resolved);
  }
  bool searched = false;
  for (; node; node = node->parent) {
    for (size_t i = 0; i < node->paths.count; ++i) {
      if (!*remaining) return -2;
      --*remaining;
      searched = true;
      int found = ipaCandidate(root, executable, node->path, node->paths.items[i], load + 6, resolved);
      if (found) return found;
    }
  }
  return searched ? 0 : -1;
}

static inline const char *ipaLeaf(const char *path) {
  const char *slash = strrchr(path, '/');
  return slash ? slash + 1 : path;
}

static inline enum IpaIssue ipaBundle(const char *app, const char *executable, uint32_t os,
                                      struct IpaProblem *problem) {
  *problem = (struct IpaProblem){0};
  char root[PATH_MAX], path[PATH_MAX];
  if (!realpath(app, root) || !realpath(executable, path) || !ipaInside(root, path)) return IPA_LIBRARY;
  // Breadth first, with a stable parent chain for inherited LC_RPATH entries.
  // Canonical paths deduplicate cycles and versioned framework symlinks.
  enum { maxImages = 1024 };
  struct IpaNode *nodes = (struct IpaNode *)calloc(maxImages, sizeof(*nodes));
  if (!nodes) return IPA_LIMIT;
  nodes[0].path = strdup(path);
  enum IpaIssue issue = nodes[0].path ? IPA_OK : IPA_LIMIT;
  size_t count = 1;
  unsigned remaining = 65536;
  size_t retainedPaths = 0;
  for (size_t i = 0; i < count && issue == IPA_OK; ++i) {
    struct IpaNode *node = &nodes[i];
    issue = ipaReadNode(node, os);
    problem->audio |= node->audio;
    // Each retained run path is at most 4 KiB. Loads are freed per image.
    retainedPaths += node->paths.count;
    if (retainedPaths > 4096) issue = IPA_LIMIT;
    if (issue != IPA_OK && node->parent) {
      snprintf(problem->owner, sizeof problem->owner, "%s", ipaLeaf(node->parent->path));
      snprintf(problem->library, sizeof problem->library, "%s", ipaLeaf(node->path));
    }
    for (size_t j = 0; j < node->loads.count && issue == IPA_OK; ++j) {
      const char *load = node->loads.items[j];
      int found = ipaResolveLoad(root, nodes[0].path, node, load, path, &remaining);
      if (found == -1) continue;
      if (found == -2) { issue = IPA_LIMIT; break; }
      if (!found) {
        snprintf(problem->owner, sizeof problem->owner, "%s", ipaLeaf(node->path));
        snprintf(problem->library, sizeof problem->library, "%s", ipaLeaf(load));
        issue = IPA_LIBRARY;
        break;
      }
      size_t k = 0;
      while (k < count && strcmp(nodes[k].path, path)) ++k;
      if (k != count) continue;
      if (count == maxImages || !(nodes[count].path = strdup(path))) { issue = IPA_LIMIT; break; }
      nodes[count++].parent = node;
    }
    ipaFreeNames(&node->loads);
  }
  for (size_t i = 0; i < count; ++i) {
    free(nodes[i].path);
    ipaFreeNames(&nodes[i].paths);
  }
  free(nodes);
  return issue;
}

// Stable receipt wording shared by Android preflight and the guest installer.
static inline const char *ipaReason(enum IpaIssue issue, bool library) {
  switch (issue) {
    case IPA_OK: return NULL;
    case IPA_ARCH: return "It has no 64-bit ARM code.";
    case IPA_TYPE: return library ? "A required library is invalid." : "The main binary is not an executable.";
    case IPA_PLATFORM: return "This is not an iOS device build.";
    case IPA_NEWER: return "Requires a newer iOS version.";
    case IPA_LIBRARY: return library ? "A required embedded framework is missing." : "Its executable is missing.";
    case IPA_ENCRYPTED: return "This app requires App Store authorization. Choose an unencrypted iOS device build from the developer.";
    case IPA_SHORT: return library ? "A required library is invalid." : "Its executable is cut short.";
    case IPA_LIMIT: return "The installer could not finish checking the required libraries.";
  }
  return "Its executable is cut short.";
}
