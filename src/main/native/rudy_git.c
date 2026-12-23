// The libgit2 calls that need its option structs, whose layout changes between versions. The rest is in Git.scala.
#include <git2.h>
#include <git2/sys/errors.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define RUDY_GIT_NO_REF 1

typedef struct {
    int agent_tried;
    int next_key;
} credential_state;

static const char *key_names[] = {"id_ed25519", "id_ecdsa", "id_rsa"};

// Called again after each rejected credential, so every one is offered once.
static int acquire_credential(git_credential **out, const char *url, const char *user, unsigned int allowed, void *payload) {
    credential_state *state = payload;
    const char *name = user ? user : "git";
    (void)url;

    if (allowed & GIT_CREDENTIAL_USERNAME) return git_credential_username_new(out, name);
    if (!(allowed & GIT_CREDENTIAL_SSH_KEY)) {
        git_error_set_str(GIT_ERROR_HTTP, "no such repository, or it is private");
        return GIT_EAUTH;
    }
    if (!state->agent_tried) {
        state->agent_tried = 1;
        if (getenv("SSH_AUTH_SOCK") && git_credential_ssh_key_from_agent(out, name) == 0) return 0;
    }
    const char *home = getenv("HOME");
    while (home && state->next_key < (int)(sizeof key_names / sizeof *key_names)) {
        char path[4096];
        snprintf(path, sizeof path, "%s/.ssh/%s", home, key_names[state->next_key++]);
        FILE *key = fopen(path, "r");
        if (key) {
            fclose(key);
            return git_credential_ssh_key_new(out, name, NULL, path, NULL);
        }
    }
    git_error_set_str(GIT_ERROR_SSH, "no accepted key in the ssh agent or ~/.ssh");
    return GIT_EAUTH;
}

static const git_remote_head *find_head(const git_remote_head **heads, size_t count, const char *ref) {
    // Same precedence as git. The peeled ^{} entry of an annotated tag is its commit.
    static const char *formats[] = {"%s", "refs/%s", "refs/tags/%s^{}", "refs/tags/%s", "refs/heads/%s"};
    char name[1024];
    for (size_t f = 0; f < sizeof formats / sizeof *formats; f++) {
        snprintf(name, sizeof name, formats[f], ref);
        for (size_t i = 0; i < count; i++)
            if (strcmp(heads[i]->name, name) == 0) return heads[i];
    }
    return NULL;
}

// Writes the commit that ref points to into out, which holds 41 bytes.
int rudy_git_resolve(const char *url, const char *ref, char *out) {
    git_remote *remote = NULL;
    const git_remote_head **heads;
    size_t count;
    credential_state state = {0};
    git_remote_callbacks callbacks;
    git_remote_init_callbacks(&callbacks, GIT_REMOTE_CALLBACKS_VERSION);
    callbacks.credentials = acquire_credential;
    callbacks.payload = &state;

    int error = git_remote_create_detached(&remote, url);
    if (!error) error = git_remote_connect(remote, GIT_DIRECTION_FETCH, &callbacks, NULL, NULL);
    if (!error) error = git_remote_ls(&heads, &count, remote);
    if (!error) {
        const git_remote_head *head = find_head(heads, count, ref);
        if (head) git_oid_tostr(out, 41, &head->oid);
        else error = RUDY_GIT_NO_REF;
    }
    git_remote_free(remote);
    return error;
}

// Fetches into repo. depth 0 fetches the whole history.
int rudy_git_fetch(git_repository *repo, const char *url, const char *refspec, int depth) {
    git_remote *remote = NULL;
    credential_state state = {0};
    char *specs[] = {(char *)refspec};
    git_strarray refspecs = {specs, 1};
    git_fetch_options options;
    git_fetch_options_init(&options, GIT_FETCH_OPTIONS_VERSION);
    options.callbacks.credentials = acquire_credential;
    options.callbacks.payload = &state;
    options.depth = depth;

    int error = git_remote_create_anonymous(&remote, repo, url);
    if (!error) error = git_remote_fetch(remote, &refspecs, &options, NULL);
    git_remote_free(remote);
    return error;
}
