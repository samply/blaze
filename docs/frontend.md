# Web Frontend

Blaze comes with a Web UI that provides a user friendly view on the FHIR data and and administrative UI.

## FHIR View

### Home <Badge type="warning" text="Since 1.15.0"/>

The home page shows the total number of resources, resource types and patients, followed by all resource types ranked by their total count. If patients are available, an age pyramid of all patients by gender is shown next to it. It's calculated by the CQL engine of Blaze, evaluating an [inline Measure](api/operation/measure-evaluate-measure.md#inline-measure) with `$evaluate-measure`. The CQL used can be shown below the pyramid.

Because the calculation can take a while on large datasets, it runs in the background as [asynchronous request](api.md#asynchronous-requests) and its result is cached in the memory of the frontend. On the first visit, the page tells that the pyramid is being calculated and shows it as soon as it's available. After that, the page always shows the last result together with its age. A visit finding a result that is at least one hour old starts an update in the background. Without visits, nothing is calculated.

The pyramid can be disabled by setting the environment variable [`ENABLE_PATIENT_DEMOGRAPHICS`](deployment/environment-variables.md#enable-patient-demographics) to `false`.

![](frontend/home.png)

## Admin UI

**TODO**

### Databases

The state of the RocksDB databases of Blaze can be inspected in the Databases section of the Admin UI, described on a [separate page](frontend/databases.md).

### Job System

The next part of the Admin UI is a job system where background jobs of Blaze can be managed. Currently, the only available job type is **(Re)Index a Search Parameter**.  

A new job can be created by clicking on the **New Job** button on the Jobs page in the Admin UI.

![](frontend/job-overview.png)

After that a page with a job form opens. For the **(Re)Index a Search Parameter** job, the URL of the search parameter has to be specified.

![](frontend/create-job.png)

After submitting the job, the job detail page will open.

![](frontend/job.png)
