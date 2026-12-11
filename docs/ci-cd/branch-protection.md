# Branch protection and repository settings

Files in this repository cannot turn on branch protection: GitHub keeps it in the repository
settings. A repository **admin** applies the settings below once, either in the web UI or with
the `gh api` commands given here. Until then, `main` is not protected (as of December 2026,
`GET /repos/rtlbd/routevpn-android/branches/main/protection` answers "Branch not protected", and
the repository has no rulesets).

## Goals for `main`

| Goal | How |
|---|---|
| Changes arrive only through pull requests | Ruleset rule "Require a pull request before merging" (applies to admins too; no bypass) |
| CI must pass | "Require status checks to pass", with the four checks below, branch up to date |
| At least one approval | 1 required approval; stale approvals dismissed on push; the last push must be approved by someone else |
| No force pushes | "Block force pushes" |
| No accidental direct pushes or deletion | Pull request rule (blocks direct pushes) and "Restrict deletions" |
| Every conversation resolved | "Require conversation resolution before merging" |

## Required status checks

These are the job names in [`.github/workflows/ci.yml`](../../.github/workflows/ci.yml). GitHub
offers a check in the settings picker only after it has run once, so add them after the pull
request that introduces the new jobs has run CI.

| Check name | Source |
|---|---|
| `Unit tests & debug build` | `ci.yml`, job `build` |
| `Go checks (libwg-go)` | `ci.yml`, job `go` |
| `Workflow lint` | `ci.yml`, job `workflow-lint` |
| `Dependency review` | `ci.yml`, job `dependency-review` (pull requests only; it is skipped on pushes to `main`, which counts as passing). Needs the repository's **dependency graph** turned on (see the settings table below). |

Renaming one of these jobs makes its required check wait forever ("Expected — Waiting for status
to be reported"). Rename a job and the ruleset in the same change window.

## Option A: ruleset via the GitHub CLI (recommended)

Rulesets are GitHub's current mechanism and are visible to everyone with read access. Run as a
repository admin, from a clone of the repository:

```sh
gh api --method POST repos/rtlbd/routevpn-android/rulesets --input - <<'JSON'
{
  "name": "main",
  "target": "branch",
  "enforcement": "active",
  "conditions": { "ref_name": { "include": ["~DEFAULT_BRANCH"], "exclude": [] } },
  "bypass_actors": [],
  "rules": [
    { "type": "deletion" },
    { "type": "non_fast_forward" },
    {
      "type": "pull_request",
      "parameters": {
        "required_approving_review_count": 1,
        "dismiss_stale_reviews_on_push": true,
        "require_code_owner_review": true,
        "require_last_push_approval": true,
        "required_review_thread_resolution": true,
        "allowed_merge_methods": ["merge", "squash"]
      }
    },
    {
      "type": "required_status_checks",
      "parameters": {
        "strict_required_status_checks_policy": true,
        "do_not_enforce_on_create": false,
        "required_status_checks": [
          { "context": "Unit tests & debug build", "integration_id": 15368 },
          { "context": "Go checks (libwg-go)", "integration_id": 15368 },
          { "context": "Workflow lint", "integration_id": 15368 },
          { "context": "Dependency review", "integration_id": 15368 }
        ]
      }
    }
  ]
}
JSON
```

`integration_id` 15368 is the GitHub Actions app, so only checks reported by this repository's
workflows satisfy the rule (a commit status with the same name from elsewhere does not).

To change it later: `gh api repos/rtlbd/routevpn-android/rulesets` lists the rulesets with their
ids; `gh api --method PUT repos/rtlbd/routevpn-android/rulesets/<id> --input file.json` replaces
one.

## Option B: the web UI

Settings → Rules → Rulesets → New ruleset → New branch ruleset:

1. **Ruleset name**: `main`. **Enforcement status**: Active. **Bypass list**: leave empty.
2. **Target branches**: Add target → Include default branch.
3. Tick **Restrict deletions** and **Block force pushes**.
4. Tick **Require a pull request before merging**, then:
   - Required approvals: **1**
   - **Dismiss stale pull request approvals when new commits are pushed**
   - **Require review from Code Owners**
   - **Require approval of the most recent reviewable push**
   - **Require conversation resolution before merging**
   - Allowed merge methods: **Merge** and **Squash**
5. Tick **Require status checks to pass**, then **Require branches to be up to date before
   merging**, and add the four checks from the table above (source: GitHub Actions).
6. Create.

Classic branch protection (Settings → Branches → Add branch protection rule for `main`) offers the
same options; use either rulesets or classic protection, not both, so there is one place to look.
With classic protection also tick **Do not allow bypassing the above settings**, so the rules apply
to admins too.

## Things to know

- **Two maintainers**: [`.github/CODEOWNERS`](../../.github/CODEOWNERS) lists the two people who
  merge pull requests today. Nobody can approve their own pull request, and "most recent push"
  approval means the other maintainer approves every pull request, including ones opened from
  Claude Code sessions under a maintainer's account. If only one maintainer is available for a
  while, a repository admin can add themselves to the ruleset's bypass list temporarily (bypass
  mode "For pull requests only"), and remove it afterwards. Do not leave a permanent bypass.
- **Code owner review** can be turned off (step 4) if CODEOWNERS is not kept current; the one
  required approval still applies.
- **Up-to-date branches** mean an extra "Update branch" click when `main` moves; it guarantees CI
  ran on what will be merged.
- **Forks**: CI runs on pull requests from forks with a read-only token and no secrets (see
  [workflows.md](workflows.md)). Keep Settings → Actions → General → "Require approval for all
  outside collaborators" for fork workflows.

## Related repository settings (manual)

| Setting | Where | Recommended | Today |
|---|---|---|---|
| Release tag protection | Settings → Rules → Rulesets → New tag ruleset | Target `v*`; restrict creation, update and deletion; bypass: the role of the people who cut releases | Not set ([secrets-and-permissions.md](secrets-and-permissions.md)) |
| Automatically delete head branches | Settings → General → Pull Requests | On | Off |
| Allow rebase merging | Settings → General → Pull Requests | Off (merge commits and squash are the documented methods) | On |
| Always suggest updating pull request branches | Settings → General → Pull Requests | On | — |
| **Dependency graph** | Settings → Code security (Advanced Security) → Dependency graph | **On: required by the `Dependency review` check**, which fails with "Forbidden" without it | Off (the dependency graph API answers 403/404) |
| Secret scanning and push protection | Settings → Code security | On (free for public repositories) | Off |
| Dependabot alerts | Settings → Code security | On | — |
| Dependabot security updates | Settings → Code security | On, optional | Off |
| Private vulnerability reporting | Settings → Code security | On | — |
| Workflow permissions | Settings → Actions → General | Read repository contents | See [secrets-and-permissions.md](secrets-and-permissions.md) |

"Today" was read from the GitHub API in December 2026; "—" means it could not be read without
admin access.

## Check that it works

1. `gh api repos/rtlbd/routevpn-android/rules/branches/main` lists the rules that apply to `main`.
2. A direct push is refused: `git push origin HEAD:main` from a branch with a new commit fails with
   "GH013: Repository rule violations found".
3. A pull request shows the four checks as **Required**, and the merge button stays disabled until
   they pass, an approval is given and every conversation is resolved.

## Not covered by CI yet

- Gradle (Android) dependencies are not in GitHub's dependency graph, so `Dependency review` sees
  only Go modules and GitHub Actions. Adding the dependency submission action
  (`gradle/actions/dependency-submission`) on pushes to `main` would add them; it needs
  `contents: write` for that job.
- Android lint is not a required check (it runs on demand in `build.yml` and needs a baseline
  first).
