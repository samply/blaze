#!/bin/bash
set -euo pipefail

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

compose_file="$1"

restart "$compose_file"
profile "$compose_file" "patient-gender-male" search-repeatedly patient-gender 2 --parameter Gender=male

restart "$compose_file"
profile "$compose_file" "patient-gender-female" search-repeatedly patient-gender 2 --parameter Gender=female

restart "$compose_file"
profile "$compose_file" "patient-gender-male-observation-8310-5" search-repeatedly patient-gender-observation-8310-5 2 --parameter Gender=male

restart "$compose_file"
profile "$compose_file" "patient-gender-female-observation-8310-5" search-repeatedly patient-gender-observation-8310-5 2 --parameter Gender=female

restart "$compose_file"
profile "$compose_file" "observation-17861-6" search-repeatedly observation-17861-6 2

restart "$compose_file"
profile "$compose_file" "observation-8310-5" search-repeatedly observation-8310-5 2

restart "$compose_file"
profile "$compose_file" "observation-72514-3" search-repeatedly observation-72514-3 2

restart "$compose_file"
profile "$compose_file" "observation-body-weight-10" search-repeatedly observation-body-weight-10 2

restart "$compose_file"
profile "$compose_file" "observation-body-weight-50" search-repeatedly observation-body-weight-50 2

restart "$compose_file"
profile "$compose_file" "observation-body-weight-100" search-repeatedly observation-body-weight-100 2

#restart "$compose_file"
#cql/search.sh hemoglobin-date-age
#cql/search.sh hemoglobin-date-age
#cql/search.sh hemoglobin-date-age

#restart "$compose_file"
#cql/search.sh calcium-date-age
#cql/search.sh calcium-date-age
#cql/search.sh calcium-date-age

#restart "$compose_file"
#cql/search.sh condition-two
#cql/search.sh condition-two
#cql/search.sh condition-two

restart "$compose_file"
profile "$compose_file" "condition-ten-frequent" search-repeatedly condition-ten-frequent 2

restart "$compose_file"
profile "$compose_file" "condition-ten-rare" search-repeatedly condition-ten-rare 2

restart "$compose_file"
profile "$compose_file" "condition-ten-frequent-vs" search-repeatedly condition-ten-frequent-vs 2

restart "$compose_file"
profile "$compose_file" "condition-ten-rare-vs" search-repeatedly condition-ten-rare-vs 2

restart "$compose_file"
profile "$compose_file" "condition-all" search-repeatedly condition-all 2

restart "$compose_file"
profile "$compose_file" "condition-all-vs" search-repeatedly condition-all-vs 2

restart "$compose_file"
profile "$compose_file" "inpatient-stress" search-repeatedly inpatient-stress 2

restart "$compose_file"
profile "$compose_file" "medication-1" search-repeatedly medication-1 2

restart "$compose_file"
profile "$compose_file" "medication-7" search-repeatedly medication-7 2

restart "$compose_file"
profile "$compose_file" "medication-ten" search-repeatedly medication-ten 2

restart "$compose_file"
profile "$compose_file" "medication-ten-list" search-repeatedly medication-ten-list 2

restart "$compose_file"
profile "$compose_file" "cardiometabolic-risk" search-repeatedly cardiometabolic-risk 2
