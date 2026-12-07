# Design Documents

This directory holds the design documents of Blaze. A design document describes a feature that involves real design decisions before it is implemented: the problem it solves, how it works, the alternatives considered and why the chosen design wins. It's reviewed and approved before the implementation starts and committed together with it.

Bug fixes and small enhancements need no design document. The GitHub issue is enough.

The format borrows ideas from [Rust RFCs](https://github.com/rust-lang/rfcs/blob/master/0000-template.md).

## Format

Start a new design document by copying [`0000-template.md`](0000-template.md) to `YYYY-MM-DD-<topic>-design.md`, using the start date and a short topic in kebab case, e.g. `2026-11-19-openvex-design.md`.

The sections are, in this order:

| Section        | Required | Content                                                                |
|----------------|----------|------------------------------------------------------------------------|
| Summary        | yes      | One paragraph explaining the design.                                   |
| Motivation     | yes      | The problem, with Goals and Non-Goals as subsections.                  |
| Usage          | no       | How the design is used and what changes for whom, by example.          |
| Design         | yes      | The technical design, its interactions and corner cases.               |
| Drawbacks      | no       | The costs and trade-offs of the design.                                |
| Alternatives   | yes      | The approaches considered, the chosen one and further decisions.       |
| Prior Art      | no       | How others solve the problem, and what standards say about it.         |
| Open Questions | no       | Open points, and what is left to the implementation.                   |
| Future Work    | no       | Natural extensions and related ideas out of scope.                     |
| Verification   | no       | How to confirm that the implementation meets the goals.                |

Leave out an optional section if there is nothing to say. Most designs have drawbacks, so think twice before leaving out that one.

The Design section names the rules the code has to follow, not the steps to write it. Implementation plans go stale once the code exists, so they're never committed.

## Status

Every design document has a status in its header:

* **Proposed:** the design is under review. A document is only proposed on a branch, never on `main`.
* **Accepted:** the design was approved. It's set before the change is merged.
* **Superseded:** a later design replaces this one as a whole. A `Superseded By` line in the header links the later design.

A later design that replaces only some sections of an accepted one updates it. The status of the updated design stays `Accepted`, because its other sections remain in force, and an `Updated By` line in its header links the later design and names the replaced sections. A design updated by several later designs gets one `Updated By` line for each.

The later design names the relationship in its own header with a `Supersedes` or an `Updates` line, the latter naming the replaced sections, so the link exists in both directions:

```markdown
- Status: Accepted
- Updated By: [CI Checks of the OpenVEX Statements per Release](2026-12-02-openvex-ci-checks-design.md) in "Rules for Adding a Statement" and "CI Check"
```

```markdown
- Status: Accepted
- Updates: [OpenVEX Statements for Blaze Images](2026-11-19-openvex-design.md) in "Rules for Adding a Statement" and "CI Check"
```

The later design restates the sections it replaces in full, so they read on their own, instead of describing only the changes.

An accepted design document is a record of the decision, not a description of the current code, so it isn't updated when the code changes later. Only its header changes, when it gets superseded or updated. A change that alters an accepted design gets a design document of its own, which says what it replaces. Errors, like a wrong name or a broken link, may still be fixed.

## Issues

The `Issues` line of the header lists the issues the design was written for. Later issues building on the design link it, so the design doesn't have to list them.
