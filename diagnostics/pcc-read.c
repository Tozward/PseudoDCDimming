#include <drm.h>
#include <drm_mode.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define MAX_CRTCS 32
#define MAX_PROPERTIES 512
#define MAX_BLOB_BYTES 512

static int query(int fd, unsigned long request, void *value) {
    int ret;
    do {
        ret = ioctl(fd, request, value);
    } while (ret < 0 && errno == EINTR);
    return ret;
}

static bool print_blob(int fd, uint32_t id) {
    struct drm_mode_get_blob blob = {.blob_id = id};
    unsigned char data[MAX_BLOB_BYTES];
    if (query(fd, DRM_IOCTL_MODE_GETPROPBLOB, &blob) < 0) {
        printf(" unavailable=%s", strerror(errno));
        return false;
    }
    if (blob.length > sizeof(data)) {
        printf(" unsupported_length=%" PRIu32, (uint32_t)blob.length);
        return false;
    }
    unsigned int expected = blob.length;
    blob.data = (uintptr_t)data;
    if (query(fd, DRM_IOCTL_MODE_GETPROPBLOB, &blob) < 0 || blob.length != expected) {
        printf(" changed_or_unavailable");
        return false;
    }
    printf(" size=%u data=", expected);
    for (unsigned int i = 0; i < expected; ++i) printf("%02x", data[i]);
    return true;
}

static int inspect_crtc(int fd, uint32_t id) {
    uint32_t ids[MAX_PROPERTIES];
    uint64_t values[MAX_PROPERTIES];
    struct drm_mode_obj_get_properties props = {
        .props_ptr = (uintptr_t)ids,
        .prop_values_ptr = (uintptr_t)values,
        .count_props = MAX_PROPERTIES,
        .obj_id = id,
        .obj_type = DRM_MODE_OBJECT_CRTC,
    };
    if (query(fd, DRM_IOCTL_MODE_OBJ_GETPROPERTIES, &props) < 0) {
        fprintf(stderr, "CRTC %" PRIu32 ": %s\n", id, strerror(errno));
        return -1;
    }
    if (props.count_props > MAX_PROPERTIES) {
        fprintf(stderr, "CRTC %" PRIu32 ": unsupported property count\n", id);
        return -1;
    }
    int matches = 0;
    for (unsigned int i = 0; i < props.count_props; ++i) {
        struct drm_mode_get_property property = {.prop_id = ids[i]};
        if (query(fd, DRM_IOCTL_MODE_GETPROPERTY, &property) < 0) continue;
        property.name[sizeof(property.name) - 1] = '\0';
        if (strcmp(property.name, "ACTIVE") == 0) {
            printf("CRTC %" PRIu32 " ACTIVE=%" PRIu64 "\n", id, values[i]);
            continue;
        }
        if (strstr(property.name, "PCC") == NULL) continue;
        printf("CRTC %" PRIu32 " %s=%" PRIu64, id, property.name, values[i]);
        if ((property.flags & DRM_MODE_PROP_BLOB) && values[i] != 0 && values[i] <= UINT32_MAX) {
            print_blob(fd, (uint32_t)values[i]);
        }
        putchar('\n');
        ++matches;
    }
    return matches;
}

int main(void) {
    int fd = open("/dev/dri/card0", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        perror("open /dev/dri/card0");
        return 1;
    }
    // Expose atomic properties to this file descriptor. This submits no display state.
    struct drm_set_client_cap cap = {.capability = DRM_CLIENT_CAP_ATOMIC, .value = 1};
    if (query(fd, DRM_IOCTL_SET_CLIENT_CAP, &cap) < 0) {
        fprintf(stderr, "Atomic property visibility unavailable: %s\n", strerror(errno));
    }
    uint32_t crtcs[MAX_CRTCS];
    struct drm_mode_card_res resources = {
        .crtc_id_ptr = (uintptr_t)crtcs,
        .count_crtcs = MAX_CRTCS,
    };
    if (query(fd, DRM_IOCTL_MODE_GETRESOURCES, &resources) < 0) {
        perror("GETRESOURCES");
        close(fd);
        return 1;
    }
    if (resources.count_crtcs == 0 || resources.count_crtcs > MAX_CRTCS) {
        fprintf(stderr, "No readable CRTC IDs\n");
        close(fd);
        return 1;
    }
    int matches = 0;
    for (unsigned int i = 0; i < resources.count_crtcs; ++i) {
        int result = inspect_crtc(fd, crtcs[i]);
        if (result > 0) matches += result;
    }
    close(fd);
    if (matches == 0) fprintf(stderr, "No readable PCC properties\n");
    return matches == 0 ? 2 : 0;
}
