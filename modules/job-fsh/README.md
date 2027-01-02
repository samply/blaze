# Job FSH

Generates the FSH of the parameters of jobs for the [Implementation Guide](../ig).

Each job module describes the parameters of its job in `resources/blaze/job/<job>/parameters.edn`. Blaze builds the specs from that description at runtime, and this module generates FSH RuleSets from it, which the hand-written FSH of the profiles and OperationDefinitions inserts:

| RuleSet                     | Inserted in                                   |
|-----------------------------|-----------------------------------------------|
| `<Name>JobParameterCodes`   | the CodeSystem of the parameters              |
| `<Name>JobInputs`           | the profile of the job                        |
| `<Name>OperationParameters` | the OperationDefinition                       |
| `<Name>ParametersSlices`    | the profile of the Parameters of the operation |

The files are generated into `modules/ig/input/fsh/generated` in each build of the Implementation Guide and aren't committed. Use `make build-ig` in the root directory to run that build.

This module depends on Clojure only, because it runs before any other module is prepared. It isn't part of the classpath of Blaze.
