# Title of the Design

- Start Date: YYYY-MM-DD
- Status: Proposed
- Supersedes: [Title of the Earlier Design](YYYY-MM-DD-<topic>-design.md)
- Updates: [Title of the Earlier Design](YYYY-MM-DD-<topic>-design.md) in "Section" and "Section"
- Issues: #0000

Optional. Keep the `Supersedes` line if this design replaces an earlier one as a whole, or an `Updates` line for each earlier design it replaces only some sections of, and remove the other lines. Restate the replaced sections in full. Remove this paragraph.

## Summary

One paragraph explaining the design.

## Motivation

Why are we doing this? Describe the problem Blaze has today, with the background needed to understand it, and the use cases the design solves.

### Goals

* What the design has to achieve. Each goal should be specific enough to check whether the design meets it.

### Non-Goals

* What the design deliberately doesn't do, even though a reader might expect it. Say why, if it isn't obvious, and whether it can be added later.

## Usage

Optional. Explain how the design is used and what changes for whom, by example: clients of the FHIR API, operators deploying Blaze or contributors working on the code. Show requests and responses, configuration, CLI calls or error messages, and migration steps if needed. Leave out how it works; that's the Design section.

## Design

The technical part. Explain the design in enough detail that its interaction with other parts of Blaze is clear, it's reasonably clear how it would be implemented and corner cases are dissected by example. Use subsections as needed. Name the rules the code has to follow, not the steps to write it.

## Drawbacks

Optional. The costs and trade-offs of the design, like complexity, performance, compatibility or operational burden.

## Alternatives

The approaches considered. Mark the chosen one and give the reasons for the choice. Record further decisions that aren't obvious from the Design section, together with their reasons.

## Prior Art

Optional. How other FHIR servers, databases or tools solve the problem, and what the FHIR specification or other standards say about it.

## Open Questions

Optional. What has to be resolved before the design is accepted, and what is left to the implementation.

## Future Work

Optional. Natural extensions of the design and related ideas out of scope.

## Verification

Optional. The checks beyond the usual unit tests that confirm the implementation meets the goals, like integration tests, CI jobs, load tests or manual checks, and what they should show.
