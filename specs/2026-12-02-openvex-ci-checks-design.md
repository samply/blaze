# CI Checks of the OpenVEX Statements per Release

- Start Date: 2026-12-02
- Status: Accepted
- Updates: [OpenVEX Statements for Blaze Images](2026-11-19-openvex-design.md) in "Rules for Adding a Statement" and "CI Check"
- Issues: #4840

## Summary

The CI checks of the OpenVEX statements are split into three jobs: a document check, a subcomponent check per image and suppression checks keyed by a pinned release. Each suppression check scans its release for the vulnerabilities of all statements whose analysis covers that release, and it never moves to a newer release. A further check ensures that every statement has a suppression check or is explicitly exempt from one. This design updates [OpenVEX Statements for Blaze Images](2026-11-19-openvex-design.md) in the sections "Rules for Adding a Statement" and "CI Check", which it restates in full.

## Motivation

The `vex-test` job of the original design checks that Trivy and Grype apply the statements of `.vex/blaze.openvex.json` by scanning a released image whose finding a statement covers. It's a matrix over the two images, and each scans a single pinned release for a single vulnerability. This doesn't scale as statements are added:

* A new statement can only be checked on that release if the scanners report its vulnerability there. That isn't always the case, e.g. if the vulnerable package version was introduced by a later release.
* Moving the release to a newer one breaks the existing checks once the newer release ships the fixed package, which is the normal outcome. It also tests statements on releases their analysis doesn't cover.
* Nothing ensures that a statement has a suppression check at all.
* The document check runs once per image, although it checks the whole document. The subcomponent check, which belongs to an image and all its covered releases, shares a job with the suppression check of a single release.

### Goals

* Let a new statement get a suppression check without changing the checks of existing statements.
* Scan each pinned release only once per scanner and registry, however many statements it checks.
* Fail the CI when a statement has no suppression check and isn't explicitly exempt from one, and when a check or exemption has no statement.
* Run each check in the job matching its scope: the document, an image, or a release.

### Non-Goals

* No retention policy for statements and checks. `SECURITY.md` doesn't define how many releases are supported, so there is no point yet at which a release stops being covered. A check is only removed together with its statements.
* No change to the document, its statements or the way the scanners match them.
* No change to what the individual checks assert. Only their grouping into jobs and the coverage check are new.

## Design

### Rules for Adding a Statement

* Every statement needs a GitHub issue with the analysis.
* The versions of the subcomponents are taken from the released images, e.g. from an SBOM, never from the dependency declarations of the build, which can differ.
* A release a statement covers is added to the releases of its image in the `vex-subcomponents-test` job.
* A statement gets a suppression check in the `vex-test` job. Its vulnerability is added to the check of a release its analysis covers and the scanners report it in. If there is none, a new check with such a release is added. Only a statement whose vulnerability the scanners don't report yet is exempt, listed with a reason in the `vex-document-test` job. Once the scanners report it, it gets a check.
* A change adding a code path that could reach the vulnerable code of a statement must remove or revise that statement. Reviewers check `.vex/` when a change touches deserialization, class loading or evaluation of code.

### CI Check

Three jobs in `.github/workflows/build.yml` check the published statements. Like the `vex-test` job before, they run on pull requests and tags, and the `pre-push-image` job, which is the target of the branch protection, needs all three.

* **`vex-test`** checks that Trivy and Grype apply the statements. It's a matrix of checks, each scanning a pinned release by digest, once from Docker Hub and once from GHCR. The jobs are named by image and release, e.g. `vex-test (blaze-frontend 1.13.0)`. The checks are:
  * Blaze 1.11.0, which ships Guava 33.7.1-jre, for CVE-2026-102554;
  * Blaze Frontend 1.13.0, which ships zlib 1.3.2-r1, for CVE-2026-4738.

  For each scanner and registry, it scans once with `.vex/blaze.openvex.json` and asserts that each vulnerability of the check is listed as suppressed by VEX and not as a finding. Both scanners list suppressed findings separately, so a suppressed finding proves both that the scanner still detects the vulnerability and that the statement matches it. A finding vanishing from a scanner database fails the check instead of passing it without testing anything. A check is never moved to a newer release.
  * Trivy runs with its default settings.
  * For the backend, Grype runs with `GRYPE_MATCH_JAVA_USING_CPES=true`. Its GitHub advisory data describes the affected range as `<=33.7.1`, and Maven ordering puts `33.7.1-jre` after `33.7.1`, so Grype misses the finding with its default settings. With CPE matching it reports the finding against the same Guava PURL, which is enough to test that it applies the statement. A comment in the job states this.
* **`vex-subcomponents-test`** checks every subcomponent without a scanner, because the suppression checks cover only some subcomponents and not every vulnerability is in the scanner databases. It's a matrix over both images, each with the releases the statements cover. From an SBOM of every release, generated by Trivy, it collects the PURLs without qualifiers and asserts that each subcomponent of the image occurs in at least one of them. This catches a wrong package name or version in any statement. It can't catch a release that ships an affected version the statement doesn't list, because it doesn't know the affected range.
* **`vex-document-test`** runs once:
  * It validates the document against the JSON schema of the OpenVEX spec with `check-jsonschema`. The spec has no releases, so the schema is pinned to a commit and its checksum. The schema only requires the IDs to be strings, so the job further checks that:
    * every product is one of the four product PURLs (two images on two registries),
    * every product has subcomponents, and every subcomponent is a PURL with a version and without qualifiers,
    * every vulnerability name and alias is a CVE or GHSA ID,
    * every statement lists both registries of an image with the same subcomponents.
  * It checks that the vulnerabilities of the `vex-test` checks, read from the workflow with `yq`, together with the exempt ones are exactly the vulnerabilities of the statements. This catches a statement without a check as well as a check or exemption without a statement. GHSA-x4c4-68gp-vrhc is exempt, because the scanners don't report it yet.
* Trivy and Grype are installed from their release archives with pinned versions, so Renovate keeps them up to date. The Grype archive is verified by its checksum, like the other tools of the workflow. The Trivy archive is verified by its Sigstore signature with Cosign instead, as in the `image-scan` job, because the IP allow list of the aquasecurity org blocks the checksum lookup of Renovate.

## Drawbacks

* The checks accumulate, roughly one per release that gets a new statement, as long as there is no retention policy.
* The coverage check reads the matrix of the `vex-test` job from the workflow file, so renaming the job or the matrix key breaks it. It then fails, instead of passing without checking anything, because it finds no check for the statements.

## Alternatives

### Releases of the Suppression Checks

1. **Key the checks by a pinned release and never move them (chosen).** A check scans one release for the vulnerabilities of all statements whose analysis covers that release and which the scanners report in it. A new statement joins such a check or gets a new one. Existing checks stay untouched, and each release is scanned only once.
2. **Move the checks to the latest release on each release.** Breaks once the latest release ships the fixed package, and tests statements on releases they weren't analysed for.
3. **One check per statement.** Simple, but scans the same release once per statement.

### Source of the Coverage Check

1. **Read the checks from the workflow with `yq` (chosen).** The matrix stays in the workflow, where actionlint checks its use, and `yq` is installed on the GitHub runners.
2. **Keep the checks in a separate data file**, from which a setup job builds the matrix with `fromJSON` and which the coverage check reads with `jq`. Avoids parsing the workflow, but adds a job and hides the matrix from actionlint.
3. **No coverage check.** Relies on review alone to give every statement a check.

## Future Work

* A retention policy for statements and checks once `SECURITY.md` defines the supported releases.

## Verification

* The `vex-test`, `vex-subcomponents-test` and `vex-document-test` jobs pass.
* A `vex-test` check fails when the statement of one of its vulnerabilities is removed from the document.
* The coverage check fails when the exemption of GHSA-x4c4-68gp-vrhc is removed, when an exemption has no statement and when a statement has no check.
