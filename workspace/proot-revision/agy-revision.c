// SPDX-License-Identifier: GPL-2.0-or-later
// RikkiHub contributors, 2026-12-18. Compiled only into the local revision launcher.
#include <errno.h>
#include <fcntl.h>
#include <json-c/json.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static char session[37];
static char markers[PATH_MAX];
static char notices[PATH_MAX];
static int inbox_fd = -1;
static int notice_fd = -1;

static int uuid(const char *s)
{
    if (strlen(s) != 36) return 0;
    for (int i = 0; i < 36; ++i) {
        if (i == 8 || i == 13 || i == 18 || i == 23) {
            if (s[i] != '-') return 0;
        } else if (!strchr("0123456789abcdef", s[i])) return 0;
    }
    return 1;
}

static int private_directory(int parent, const char *name)
{
    int fd = openat(parent, name, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -1;
    struct stat st;
    if (fstat(fd, &st) || st.st_uid != geteuid() || (st.st_mode & 0077)) {
        close(fd);
        return -1;
    }
    return fd;
}

// A single invocation owns exactly one session. Only its inbox goes into the guest.
int agy_revision_bind(const char *host, const char *guest)
{
    const char *base = getenv("RIKKIHUB_AGY_REVISION");
    if (!base || *base != '/' || strlen(base) > PATH_MAX - 96) return -1;
    const char *sid = strrchr(base, '/') + 1;
    if (!uuid(sid)) return -1;
    char source[PATH_MAX], destination[PATH_MAX], resolved[PATH_MAX];
    snprintf(source, sizeof source, "%s/inbox", base);
    snprintf(destination, sizeof destination, "/root/.gemini/antigravity-cli/brain/%s/.system_generated/messages", sid);
    if (strcmp(host, source) && (!guest || strcmp(guest, destination))) return 0;
    if (strcmp(host, source) || !guest || strcmp(guest, destination) || inbox_fd >= 0) return -1;
    if (!realpath(base, resolved) || strcmp(base, resolved)) return -1;
    int root = private_directory(AT_FDCWD, base);
    if (root < 0) return -1;
    inbox_fd = private_directory(root, "inbox");
    notice_fd = private_directory(root, "notices");
    close(root);
    if (inbox_fd < 0 || notice_fd < 0) return -1;
    memcpy(session, sid, sizeof session);
    snprintf(markers, sizeof markers, "%s/inbox/undelivered/", base);
    snprintf(notices, sizeof notices, "%s/notices/", base);
    return 1;
}

static int matches(struct json_object *m, const char *key, const char *expected)
{
    struct json_object *value;
    return json_object_object_get_ex(m, key, &value) && json_object_is_type(value, json_type_string)
        && (size_t)json_object_get_string_len(value) == strlen(expected)
        && !memcmp(json_object_get_string(value), expected, strlen(expected));
}

static int restart_notice(const char *input, int len, const char *id)
{
    static const char text[] =
        "[Notice] All your subagents and background tasks have been stopped due to server restart. "
        "If you want a subagent to continue working, it needs to be revived by sending it a new message. "
        "If resuming work, please check on status and restart as needed.";
    struct json_tokener *parser = json_tokener_new_ex(8);
    if (!parser) return 0;
    json_tokener_set_flags(parser, JSON_TOKENER_STRICT | JSON_TOKENER_VALIDATE_UTF8);
    struct json_object *m = json_tokener_parse_ex(parser, input, len);
    struct json_object *hidden, *extra;
    int accept = json_tokener_get_error(parser) == json_tokener_success
        && json_tokener_get_parse_end(parser) == (size_t)len
        && json_object_is_type(m, json_type_object)
        && matches(m, "id", id) && matches(m, "recipient", session)
        && matches(m, "sender", "system") && matches(m, "priority", "MESSAGE_PRIORITY_LOW")
        && matches(m, "content", text)
        && json_object_object_get_ex(m, "hideFromUser", &hidden)
        && json_object_is_type(hidden, json_type_boolean) && json_object_get_boolean(hidden)
        && !json_object_object_get_ex(m, "stepPayload", &extra)
        && !json_object_object_get_ex(m, "sourceMetadata", &extra);
    json_object_put(m);
    json_tokener_free(parser);
    return accept;
}

// A completed JSON record is published before the corresponding delivery marker.
int agy_revision_route(char *path)
{
    if (inbox_fd < 0 || strncmp(path, markers, strlen(markers))) return 0;
    const char *id = path + strlen(markers);
    if (!uuid(id)) return 0;
    char file[42];
    snprintf(file, sizeof file, "%s.json", id);
    int fd = openat(inbox_fd, file, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return 0;
    struct stat before, current;
    char input[4096];
    int accepted = !fstat(fd, &before) && S_ISREG(before.st_mode)
        && before.st_nlink == 1 && before.st_uid == geteuid()
        && before.st_size > 0 && before.st_size < (off_t)sizeof input
        && read(fd, input, sizeof input) == before.st_size
        && restart_notice(input, (int)before.st_size, id);
    close(fd);
    if (!accepted) return 0;
    if (fstatat(inbox_fd, file, &current, AT_SYMLINK_NOFOLLOW)
        || before.st_dev != current.st_dev || before.st_ino != current.st_ino
        || before.st_size != current.st_size || current.st_nlink != 1) return 0;
    if (!fstatat(notice_fd, file, &current, AT_SYMLINK_NOFOLLOW) || errno != ENOENT) return -EEXIST;
    if (renameat(inbox_fd, file, notice_fd, file)) return -errno;
    // The new directory prefix is shorter. Preserve the marker name byte for byte.
    memmove(path + strlen(notices), id, 37);
    memcpy(path, notices, strlen(notices));
    return 0;
}
