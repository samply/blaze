# FHIR Search Performance

## TL;DR

Under ideal conditions, Blaze can execute a FHIR Search query for a single code at a rate of **8.1 million resources per second** and export the matching resources at **280,000 resources per second**. This performance is independent of the total number of resources held in the database.

## Systems

The following systems, with increasing resources, were used for the performance evaluation:

| System | Provider | CPU         | Cores |     RAM | SSD                           |
|--------|----------|-------------|------:|--------:|-------------------------------|
| LEA25  | on-prem  | EPYC 7543P  |     4 |  32 GiB | 3.2 TB Intel P5600 over vSAN  |
| LEA36  | on-prem  | EPYC 7543P  |     8 |  64 GiB | 3.2 TB Intel P5600 over vSAN  |
| LEA47  | on-prem  | EPYC 7543P  |    16 | 128 GiB | 3.2 TB Intel P5600 over vSAN  |
| LEA58  | on-prem  | EPYC 7543P  |    32 | 256 GiB | 3.2 TB Intel P5600 over vSAN  |
| LEA79  | on-prem  | EPYC 9555   |   128 | 512 GiB | 12.8 TB Huawei OceanDisk 300P |
| A5N46  | on-prem  | Ryzen 9900X |    24 |  96 GiB | 4 TB Samsung 990 Pro          |

All systems were configured according to the [Production Configuration](../production-configuration.md) Guide.

On all systems, the heap memory and the block cache were each configured to use 1/4 of the total available RAM. Consequently, the Blaze process itself uses about half of the available system memory, leaving the remainder for the file system cache.

On A5N46, the measurements were done with [direct reads](../deployment/environment-variables.md#resource-db-direct-reads) in the resource database (`RESOURCE_DB_DIRECT_READS=true` and `DB_RESOURCE_STORE_KV_THREADS=64`), because its RAM is too small to keep both the index and the resource contents in the page cache. Without direct reads, downloads of large result sets push the index out of the page cache, so that their duration varies between measurements. In addition, the heap was fixed with `-Xms24g`, so that the memory left for the page cache doesn't change while the JVM grows and shrinks its heap.

## Datasets

The following datasets were used:

| Dataset | History  | # Pat. ¹ | # Res. ² | # Obs. ³ | Size on SSD |
|---------|----------|---------:|---------:|---------:|------------:|
| 100k    | 10 years |    100 k |    104 M |     59 M |     110 GiB |
| 1M      | 10 years |      1 M |   1044 M |    593 M |    1045 GiB |

¹ Number of Patients, ² Total Number of Resources, ³ Number of Observations

The creation of these datasets is described in the [Synthea section](./synthea/README.md). The disk size was measured after a full manual compaction of the database. The actual disk size can be up to 50% higher, depending on the state of the background compaction process.

## Simple Code Search

This section evaluates the performance of FHIR Search for selecting Observation resources with a specific code.

### Script

The script `simple-code-search.sh` is used.

### Counting

| System | Dataset | Code    | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA36  | 100k    | 8310-5  |  115 k |     0.06 |  0.003 |  1.92 M |
| LEA36  | 100k    | 55758-7 |  1.0 M |     0.49 |  0.005 |  2.04 M |
| LEA36  | 100k    | 72514-3 |  2.7 M |     1.28 |  0.022 |  2.11 M |
| LEA47  | 100k    | 8310-5  |  115 k |     0.06 |  0.001 |  1.92 M |
| LEA47  | 100k    | 55758-7 |  1.0 M |     0.50 |  0.010 |  2.00 M |
| LEA47  | 100k    | 72514-3 |  2.7 M |     1.34 |  0.026 |  2.01 M |
| LEA58  | 100k    | 8310-5  |  115 k |     0.07 |  0.002 |  1.64 M |
| LEA58  | 100k    | 55758-7 |  1.0 M |     0.54 |  0.020 |  1.85 M |
| LEA58  | 100k    | 72514-3 |  2.7 M |     1.43 |  0.045 |  1.89 M |
| LEA47  | 1M      | 8310-5  |  1.2 M |     0.30 |  0.017 |   3.8 M |
| LEA47  | 1M      | 55758-7 | 10.1 M |     2.65 |  0.025 |   3.8 M |
| LEA47  | 1M      | 72514-3 | 27.3 M |     8.08 |  0.034 |   3.4 M |
| LEA58  | 1M      | 8310-5  |  1.2 M |     0.39 |  0.009 |   3.0 M |
| LEA58  | 1M      | 55758-7 | 10.1 M |     2.84 |  0.026 |   3.6 M |
| LEA58  | 1M      | 72514-3 | 27.3 M |     7.52 |  0.138 |   3.6 M |
| LEA79  | 1M      | 8310-5  |  1.2 M |     0.19 |  0.002 |   6.2 M |
| LEA79  | 1M      | 55758-7 | 10.1 M |     1.46 |  0.005 |   6.9 M |
| LEA79  | 1M      | 72514-3 | 27.3 M |     3.56 |  0.059 |   7.7 M |
| A5N46  | 1M      | 8310-5  |  1.2 M |     0.15 |  0.002 |   7.7 M |
| A5N46  | 1M      | 55758-7 | 10.1 M |     1.25 |  0.016 |   8.1 M |
| A5N46  | 1M      | 72514-3 | 27.3 M |     4.12 |  0.109 |   6.6 M |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/simple-code-search-download-1M.txt"
  title="Simple Code Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="300"
  :series="['0.2 % hits', '2 % hits', '5 % hits']" />

| System | Dataset | Code    | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA36  | 100k    | 8310-5  |  115 k |     1.90 |  0.016 | 60.53 k |  
| LEA36  | 100k    | 55758-7 |  1.0 M |    15.45 |  0.121 | 64.72 k |
| LEA36  | 100k    | 72514-3 |  2.7 M |    41.09 |  0.530 | 65.71 k |
| LEA47  | 100k    | 8310-5  |  115 k |     2.00 |  0.021 | 57.50 k |  
| LEA47  | 100k    | 55758-7 |  1.0 M |    15.99 |  0.147 | 62.54 k |
| LEA47  | 100k    | 72514-3 |  2.7 M |    43.48 |  0.128 | 62.10 k |
| LEA58  | 100k    | 8310-5  |  115 k |     1.96 |  0.039 | 58.67 k |  
| LEA58  | 100k    | 55758-7 |  1.0 M |    16.61 |  0.161 | 60.20 k |
| LEA58  | 100k    | 72514-3 |  2.7 M |    43.84 |  0.124 | 61.59 k |         
| LEA47  | 1M      | 8310-5  |  1.2 M |     8.87 |  0.179 | 130.6 k |
| LEA47  | 1M      | 55758-7 | 10.1 M |   111.26 |  4.385 |  91.1 k |
| LEA47  | 1M      | 72514-3 | 27.3 M |   435.80 | 12.001 |  62.7 k |
| LEA58  | 1M      | 8310-5  |  1.2 M |    20.70 |  0.320 |  56.0 k |         
| LEA58  | 1M      | 55758-7 | 10.1 M |   171.60 |  4.241 |  59.1 k |         
| LEA58  | 1M      | 72514-3 | 27.3 M |   497.29 | 26.969 |  55.0 k |
| LEA79  | 1M      | 8310-5  |  1.2 M |     4.43 |  0.143 | 261.6 k |
| LEA79  | 1M      | 55758-7 | 10.1 M |    37.00 |  0.229 | 274.1 k |
| LEA79  | 1M      | 72514-3 | 27.3 M |    99.66 |  0.618 | 274.4 k |
| A5N46  | 1M      | 8310-5  |  1.2 M |     4.89 |  0.053 | 237.2 k |
| A5N46  | 1M      | 55758-7 | 10.1 M |    38.60 |  0.163 | 262.7 k |
| A5N46  | 1M      | 72514-3 | 27.3 M |   109.11 |  0.071 | 250.6 k |

¹ resources per second

### Downloading Resources with Subsetting

If only a subset of a resource's information is needed, the `_elements` search parameter can be used to retrieve only specific properties. In this case, `_elements=subject` was used.

| System | Dataset | Code    | # Hits | Time (s) | StdDev |  Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|---------:|
| LEA36  | 100k    | 8310-5  |  115 k |     1.26 |  0.009 |  91.27 k |
| LEA36  | 100k    | 55758-7 |  1.0 M |     9.70 |  0.070 | 103.09 k |
| LEA36  | 100k    | 72514-3 |  2.7 M |    25.82 |  0.440 | 104.57 k |
| LEA47  | 100k    | 8310-5  |  115 k |     1.34 |  0.009 |  85.82 k |
| LEA47  | 100k    | 55758-7 |  1.0 M |     9.95 |  0.065 | 100.50 k |
| LEA47  | 100k    | 72514-3 |  2.7 M |    26.76 |  0.284 | 100.90 k |
| LEA58  | 100k    | 8310-5  |  115 k |     1.28 |  0.017 |  89.84 k |
| LEA58  | 100k    | 55758-7 |  1.0 M |    10.55 |  0.209 |  94.79 k |
| LEA58  | 100k    | 72514-3 |  2.7 M |    27.15 |  0.749 |  99.45 k |
| LEA47  | 1M      | 8310-5  |  1.2 M |     6.82 |  0.020 |  170.0 k |
| LEA47  | 1M      | 55758-7 | 10.1 M |   104.34 |  7.340 |   97.2 k |
| LEA47  | 1M      | 72514-3 | 27.3 M |   421.83 |  1.422 |   64.8 k |
| LEA58  | 1M      | 8310-5  |  1.2 M |    15.42 |  0.208 |   75.1 k |          
| LEA58  | 1M      | 55758-7 | 10.1 M |   124.03 |  1.024 |   81.8 k |          
| LEA58  | 1M      | 72514-3 | 27.3 M |   343.16 |  1.412 |   79.7 k |
| LEA79  | 1M      | 8310-5  |  1.2 M |     3.09 |  0.118 |  374.6 k |
| LEA79  | 1M      | 55758-7 | 10.1 M |    26.58 |  0.087 |  381.5 k |
| LEA79  | 1M      | 72514-3 | 27.3 M |    72.55 |  0.128 |  376.9 k |
| A5N46  | 1M      | 8310-5  |  1.2 M |     4.43 |  0.075 |  261.8 k |
| A5N46  | 1M      | 55758-7 | 10.1 M |    38.02 |  0.009 |  266.7 k |
| A5N46  | 1M      | 72514-3 | 27.3 M |   107.79 |  0.005 |  253.7 k |

¹ resources per second

## Multiple Codes Search

This section evaluates the performance of FHIR Search for selecting Observation resources with multiple codes.

The following codes were used:

* 10 LOINC codes from `observation-codes-small-10.txt`
* 100 LOINC codes from `observation-codes-small-100.txt`, the least frequent ones in the dataset

### Script

The script `multiple-codes-search.sh` is used.

### Counting

| System | Dataset | Codes | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 10    |  2.8 M |     0.61 |  0.017 |   4.7 M |
| LEA79  | 1M      | 100   |  2.7 M |     0.67 |  0.018 |   4.1 M |
| A5N46  | 1M      | 10    |  2.8 M |     0.49 |  0.002 |   5.8 M |
| A5N46  | 1M      | 100   |  2.7 M |     0.61 |  0.002 |   4.5 M |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/multiple-codes-search-download-1M.txt"
  title="Multiple Codes Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="300"
  :series="['10 codes', '100 codes']" />

| System | Dataset | Codes | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 10    |  2.8 M |    10.92 |  0.113 | 260.2 k |
| LEA79  | 1M      | 100   |  2.7 M |    11.70 |  0.088 | 234.4 k |
| A5N46  | 1M      | 10    |  2.8 M |    11.88 |  0.119 | 239.1 k |
| A5N46  | 1M      | 100   |  2.7 M |    13.68 |  0.287 | 200.4 k |

¹ resources per second

## Multiple Codes Search – ValueSet

This section evaluates the performance of FHIR Search for selecting Observation and Condition resources with multiple codes using the in-modifier with a VCL value set URL.

The following codes were used:

* 10 LOINC codes from `observation-codes-small-10.txt` for Observations
* 100 LOINC codes from `observation-codes-small-100.txt`, the least frequent ones in the dataset, for Observations
* about 10k SNOMED CT codes of inflammatory disorders, given by the VCL expression `(http://snomed.info/sct)concept<<128139000`, for Conditions
* about 100k SNOMED CT codes of the disease hierarchy, given by the VCL expression `(http://snomed.info/sct)concept<<64572001`, for Conditions

Only a small part of the 10k and 100k SNOMED CT codes is used by the Conditions of the dataset. So these tests show the cost of the codes of a value set without matching resources.

### Script

The script `multiple-codes-search-vs.sh` is used. The tests with the SNOMED CT codes need SNOMED CT enabled in the terminology service (see [`ENABLE_TERMINOLOGY_SNOMED_CT`](../deployment/environment-variables.md#enable-terminology-snomed-ct)).

### Counting

| System | Dataset | Codes | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 10    |  2.8 M |     0.54 |  0.004 |   5.3 M |
| LEA79  | 1M      | 100   |  2.7 M |     0.72 |  0.003 |   3.8 M |
| LEA79  | 1M      | 10k   |  3.2 M |     0.69 |  0.003 |   4.6 M |
| LEA79  | 1M      | 100k  |  8.1 M |     2.38 |  0.015 |   3.4 M |
| A5N46  | 1M      | 10    |  2.8 M |     0.52 |  0.002 |   5.5 M |
| A5N46  | 1M      | 100   |  2.7 M |     0.61 |  0.002 |   4.5 M |
| A5N46  | 1M      | 10k   |  3.2 M |     0.65 |  0.001 |   4.8 M |
| A5N46  | 1M      | 100k  |  8.1 M |     2.01 |  0.013 |   4.0 M |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/multiple-codes-search-vs-download-1M.txt"
  title="Multiple Codes Search – ValueSet - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="300"
  :series="['10 codes', '100 codes', '10k codes', '100k codes']" />

| System | Dataset | Codes | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 10    |  2.8 M |    11.06 |  0.046 | 256.8 k |
| LEA79  | 1M      | 100   |  2.7 M |    11.25 |  0.263 | 242.9 k |
| LEA79  | 1M      | 10k   |  3.2 M |    20.94 |  0.676 | 150.9 k |
| LEA79  | 1M      | 100k  |  8.1 M |   335.04 |  0.210 |  24.1 k |
| A5N46  | 1M      | 10    |  2.8 M |    11.57 |  0.243 | 245.5 k |
| A5N46  | 1M      | 100   |  2.7 M |    13.07 |  0.218 | 208.9 k |
| A5N46  | 1M      | 10k   |  3.2 M |    22.41 |  0.253 | 141.0 k |
| A5N46  | 1M      | 100k  |  8.1 M |   277.01 |  0.151 |  29.1 k |

¹ resources per second

## Multiple Search Parameter Search

This section evaluates the performance of FHIR search queries with multiple search parameters and multiple codes.

Two sets of codes were used:

| Category    | Name  | Codes                                     |
|-------------|-------|-------------------------------------------|
| laboratory  | top-5 | 49765-1, 20565-8, 2069-3, 38483-4, 2339-0 |
| vital-signs | low-5 | 2713-6, 8478-0, 8310-5, 77606-2, 9843-4   |

### Script

The script `observation-final-category-multiple-codes-search.sh` is used.

### Counting

| System | Dataset | Category    | Codes | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------------|------:|-------:|---------:|-------:|--------:|
| LEA47  | 1M      | laboratory  | top-5 | 90.3 M |   398.47 |  1.039 | 226.5 k |
| LEA47  | 1M      | vital-signs | low-5 |  3.5 M |     5.45 |  0.436 | 646.7 k |
| LEA58  | 1M      | laboratory  | top-5 | 90.3 M |   352.50 |  8.995 | 256.1 k |
| LEA58  | 1M      | vital-signs | low-5 |  3.5 M |     1.43 |  0.018 |   2.5 M |
| LEA79  | 1M      | laboratory  | top-5 | 90.3 M |   127.18 |  2.345 | 709.8 k |
| LEA79  | 1M      | vital-signs | low-5 |  3.5 M |     0.77 |  0.014 |   4.6 M |
| A5N46  | 1M      | laboratory  | top-5 | 90.3 M |   125.37 |  0.601 | 720.0 k |
| A5N46  | 1M      | vital-signs | low-5 |  3.5 M |     2.17 |  0.124 |   1.6 M |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/multiple-search-param-search-download-1M.txt"
  title="Multiple Search Param Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="180"
  :series="['laboratory', 'vital-signs']" />

| System | Dataset | Category    | Codes | # Hits | Time (s) |  StdDev | Res/s ¹ |
|--------|---------|-------------|------:|-------:|---------:|--------:|--------:|
| LEA47  | 1M      | laboratory  | top-5 | 90.3 M |  2923.45 |   7.951 |  30.9 k |
| LEA47  | 1M      | vital-signs | low-5 |  3.5 M |   153.07 |  29.422 |  23.0 k |
| LEA58  | 1M      | laboratory  | top-5 | 90.3 M |  2490.08 | 101.868 |  36.2 k |
| LEA58  | 1M      | vital-signs | low-5 |  3.5 M |    62.43 |   0.356 |  56.5 k |
| LEA79  | 1M      | laboratory  | top-5 | 90.3 M |   662.72 |   0.319 | 136.2 k |
| LEA79  | 1M      | vital-signs | low-5 |  3.5 M |    27.30 |   0.187 | 129.1 k |
| A5N46  | 1M      | laboratory  | top-5 | 90.3 M |   487.75 |   0.200 | 185.1 k |
| A5N46  | 1M      | vital-signs | low-5 |  3.5 M |    38.60 |   0.130 |  91.3 k |

¹ resources per second

### Downloading Resources with Subsetting

If only a subset of a resource's information is needed, the `_elements` search parameter can be used to retrieve only specific properties. In this case, `_elements=subject` was used.

| System | Dataset | Category    | Codes | # Hits | Time (s) |  StdDev | Res/s ¹ |
|--------|---------|-------------|------:|-------:|---------:|--------:|--------:|
| LEA47  | 1M      | laboratory  | top-5 | 90.3 M |  2625.21 |  24.973 |  34.4 k |
| LEA47  | 1M      | vital-signs | low-5 |  3.5 M |   118.72 |   0.099 |  29.7 k |
| LEA58  | 1M      | laboratory  | top-5 | 90.3 M |  2200.60 | 232.968 |  41.0 k |
| LEA58  | 1M      | vital-signs | low-5 |  3.5 M |    54.94 |   5.827 |  64.2 k |
| LEA79  | 1M      | laboratory  | top-5 | 90.3 M |   657.35 |   0.573 | 137.3 k |
| LEA79  | 1M      | vital-signs | low-5 |  3.5 M |    26.73 |   0.037 | 131.8 k |
| A5N46  | 1M      | laboratory  | top-5 | 90.3 M |   477.04 |   0.481 | 189.2 k |
| A5N46  | 1M      | vital-signs | low-5 |  3.5 M |    38.19 |   0.049 |  92.3 k |

¹ resources per second

## Forward Chaining Search

This section evaluates the performance of FHIR search queries with one forward chaining search parameter.

### Script

The script `forward-chaining-search.sh` is used.

### Counting

| System | Dataset | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      |   13 k |     0.81 |  0.004 |  16.0 k |
| LEA79  | 1M      |   13 k |     0.56 |  0.003 |  23.2 k |
| A5N46  | 1M      |   13 k |     0.44 |  0.006 |  29.6 k |

¹ resources per second

### Downloading Resources

| System | Dataset | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      |   13 k |     8.15 |  0.029 |   1.6 k |
| LEA79  | 1M      |   13 k |     1.85 |  0.002 |   7.0 k |
| A5N46  | 1M      |   13 k |     1.40 |  0.090 |   9.3 k |

¹ resources per second

## Token and Forward Chaining Search

This section evaluates the performance of FHIR search queries with one badly discriminating token search parameter and one well discriminating forward chaining search parameter.

### Script

The script `token-forward-chaining-search.sh` is used.

### Counting

| System | Dataset | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      |   32 k |     0.30 |  0.010 | 105.2 k |
| LEA79  | 1M      |   32 k |     0.11 |  0.003 | 298.3 k |
| A5N46  | 1M      |   32 k |     0.10 |  0.003 | 326.4 k |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/token-forward-chaining-search-download-1M.txt"
  title="Token and Forward Chaining Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="30"
  :series="['32 k hits']" />

| System | Dataset | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      |   32 k |     3.95 |  0.042 |   8.0 k |
| LEA79  | 1M      |   32 k |     1.55 |  0.023 |  20.4 k |
| A5N46  | 1M      |   32 k |     1.32 |  0.015 |  24.0 k |

¹ resources per second

## Code and Value Search

This section evaluates the performance of FHIR Search for selecting Observation resources with a specific code and value.

### Script

The script `code-value-search.sh` is used.

### Counting

| System | Dataset | Code    | Value | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|------:|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 29463-7 |  26.8 |  1.6 M |     4.21 |  0.573 | 371.0 k |
| LEA79  | 1M      | 29463-7 |  79.5 |  7.9 M |     3.77 |  0.061 |   2.1 M |
| LEA79  | 1M      | 29463-7 |   183 | 15.9 M |     3.81 |  0.079 |   4.2 M |
| A5N46  | 1M      | 29463-7 |  26.8 |  1.6 M |    53.18 |  0.097 |  29.4 k |
| A5N46  | 1M      | 29463-7 |  79.5 |  7.9 M |    53.15 |  0.317 | 147.8 k |
| A5N46  | 1M      | 29463-7 |   183 | 15.9 M |    60.16 |  0.079 | 264.4 k |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/code-value-search-download-1M.txt"
  title="Code and Value Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="70"
  :series="['value 26.8', 'value 79.5', 'value 183']" />

| System | Dataset | Code    | Value | # Hits | Time (s) | StdDev |  Res/s ¹ |
|--------|---------|---------|------:|-------:|---------:|-------:|---------:|
| LEA79  | 1M      | 29463-7 |  26.8 |  1.6 M |   201.08 |  0.201 |    7.8 k |
| LEA79  | 1M      | 29463-7 |  79.5 |  7.9 M |   235.98 | 18.007 |   33.3 k |
| LEA79  | 1M      | 29463-7 |   183 | 15.9 M |   253.04 |  1.651 |   62.9 k |
| A5N46  | 1M      | 29463-7 |  26.8 |  1.6 M |   570.84 |  0.359 |    2.7 k |
| A5N46  | 1M      | 29463-7 |  79.5 |  7.9 M |   735.15 |  0.348 |   10.7 k |
| A5N46  | 1M      | 29463-7 |   183 | 15.9 M |  1109.72 |  3.492 |   14.3 k |

¹ resources per second

### Downloading Resources with Subsetting

If only a subset of a resource's information is needed, the `_elements` search parameter can be used to retrieve only specific properties. In this case, `_elements=subject` was used.

| System | Dataset | Code    | Value | # Hits | Time (s) | StdDev |  Res/s ¹ |
|--------|---------|---------|------:|-------:|---------:|-------:|---------:|
| LEA79  | 1M      | 29463-7 |  26.8 |  1.6 M |   200.55 |  0.214 |    7.8 k |
| LEA79  | 1M      | 29463-7 |  79.5 |  7.9 M |   222.41 |  0.084 |   35.3 k |
| LEA79  | 1M      | 29463-7 |   183 | 15.9 M |   250.81 |  0.190 |   63.4 k |
| A5N46  | 1M      | 29463-7 |  26.8 |  1.6 M |   572.10 |  0.203 |    2.7 k |
| A5N46  | 1M      | 29463-7 |  79.5 |  7.9 M |   738.49 |  4.237 |   10.6 k |
| A5N46  | 1M      | 29463-7 |   183 | 15.9 M |  1106.69 |  0.342 |   14.4 k |

¹ resources per second

## Code and Date Search

This section evaluates the performance of FHIR Search for selecting Observation resources with a specific code and date.

### Script

The script `code-date-search.sh` is used.

### Counting

| System | Dataset | Code    | Date | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-----:|-------:|---------:|-------:|--------:|
| LEA47  | 1M      | 8310-5  | 2013 |   50 k |     0.42 |  0.006 | 119.1 k | 
| LEA47  | 1M      | 8310-5  | 2019 |   85 k |     0.42 |  0.008 | 200.9 k | 
| LEA47  | 1M      | 8310-5  | 2020 |  273 k |     0.45 |  0.001 | 601.3 k |
| LEA47  | 1M      | 55758-7 | 2013 |  549 k |    18.38 |  2.954 |  29.9 k | 
| LEA47  | 1M      | 55758-7 | 2019 |  1.0 M |    16.52 |  0.112 |  63.2 k | 
| LEA47  | 1M      | 55758-7 | 2020 |  1.1 M |    16.74 |  0.238 |  63.9 k |
| LEA47  | 1M      | 72514-3 | 2013 |  1.4 M |   220.21 | 38.049 |   6.6 k | 
| LEA47  | 1M      | 72514-3 | 2019 |  2.8 M |   278.23 | 10.056 |  10.2 k | 
| LEA47  | 1M      | 72514-3 | 2020 |  2.9 M |   274.85 | 20.144 |  10.7 k |
| LEA58  | 1M      | 8310-5  | 2013 |   50 k |     0.41 |  0.009 | 121.7 k | 
| LEA58  | 1M      | 8310-5  | 2019 |   85 k |     0.41 |  0.008 | 208.2 k | 
| LEA58  | 1M      | 8310-5  | 2020 |  273 k |     0.41 |  0.003 | 662.0 k |
| LEA58  | 1M      | 55758-7 | 2013 |  549 k |     9.45 |  0.038 |  58.0 k | 
| LEA58  | 1M      | 55758-7 | 2019 |  1.0 M |     9.68 |  0.025 | 107.8 k | 
| LEA58  | 1M      | 55758-7 | 2020 |  1.1 M |     9.57 |  0.020 | 111.8 k |
| LEA58  | 1M      | 72514-3 | 2013 |  1.4 M |    16.96 |  0.180 |  85.1 k | 
| LEA58  | 1M      | 72514-3 | 2019 |  2.8 M |    17.01 |  0.076 | 167.1 k | 
| LEA58  | 1M      | 72514-3 | 2020 |  2.9 M |    17.29 |  0.085 | 170.2 k |
| LEA79  | 1M      | 8310-5  | 2013 |   50 k |     0.22 |  0.000 | 228.8 k |
| LEA79  | 1M      | 8310-5  | 2019 |   85 k |     0.22 |  0.001 | 386.7 k |
| LEA79  | 1M      | 8310-5  | 2020 |  273 k |     0.23 |  0.011 |   1.2 M |
| LEA79  | 1M      | 55758-7 | 2013 |  549 k |     2.38 |  0.115 | 230.4 k |
| LEA79  | 1M      | 55758-7 | 2019 |  1.0 M |     2.48 |  0.195 | 419.9 k |
| LEA79  | 1M      | 55758-7 | 2020 |  1.1 M |     2.44 |  0.161 | 438.5 k |
| LEA79  | 1M      | 72514-3 | 2013 |  1.4 M |     4.70 |  0.105 | 307.0 k |
| LEA79  | 1M      | 72514-3 | 2019 |  2.8 M |     4.85 |  0.391 | 585.8 k |
| LEA79  | 1M      | 72514-3 | 2020 |  2.9 M |     5.02 |  0.486 | 585.7 k |
| A5N46  | 1M      | 8310-5  | 2013 |   50 k |     0.26 |  0.030 | 192.3 k | 
| A5N46  | 1M      | 8310-5  | 2019 |   85 k |     0.26 |  0.015 | 328.5 k | 
| A5N46  | 1M      | 8310-5  | 2020 |  273 k |     0.25 |  0.006 |   1.1 M |
| A5N46  | 1M      | 55758-7 | 2013 |  549 k |    40.72 |  0.510 |  13.5 k | 
| A5N46  | 1M      | 55758-7 | 2019 |  1.0 M |    40.13 |  0.070 |  26.0 k | 
| A5N46  | 1M      | 55758-7 | 2020 |  1.1 M |    39.83 |  0.070 |  26.9 k |
| A5N46  | 1M      | 72514-3 | 2013 |  1.4 M |    53.44 |  0.792 |  27.0 k | 
| A5N46  | 1M      | 72514-3 | 2019 |  2.8 M |    50.19 |  0.377 |  56.6 k | 
| A5N46  | 1M      | 72514-3 | 2020 |  2.9 M |    49.06 |  0.179 |  60.0 k |

¹ resources per second

### Downloading Resources

| System | Dataset | Code    | Date | # Hits | Time (s) |  StdDev | Res/s ¹ |
|--------|---------|---------|-----:|-------:|---------:|--------:|--------:|
| LEA47  | 1M      | 8310-5  | 2013 |   50 k |     5.93 |   0.016 |   8.5 k |
| LEA47  | 1M      | 8310-5  | 2019 |   85 k |     6.60 |   0.025 |  12.9 k |
| LEA47  | 1M      | 8310-5  | 2020 |  273 k |     9.89 |   0.062 |  27.6 k |
| LEA47  | 1M      | 55758-7 | 2013 |  549 k |   253.20 |   1.566 |   2.2 k |
| LEA47  | 1M      | 55758-7 | 2019 |  1.0 M |   470.48 | 266.452 |   2.2 k |
| LEA47  | 1M      | 55758-7 | 2020 |  1.1 M |   274.58 |  10.132 |   3.9 k |
| LEA47  | 1M      | 72514-3 | 2013 |  1.4 M |  3107.67 | 498.287 |     464 |
| LEA47  | 1M      | 72514-3 | 2019 |  2.8 M |  4180.95 | 150.134 |     680 |
| LEA47  | 1M      | 72514-3 | 2020 |  2.9 M |  4316.09 |   9.551 |     682 |
| LEA58  | 1M      | 8310-5  | 2013 |   50 k |     6.06 |   0.025 |   8.3 k |
| LEA58  | 1M      | 8310-5  | 2019 |   85 k |     6.75 |   0.057 |  12.6 k |
| LEA58  | 1M      | 8310-5  | 2020 |  273 k |    10.03 |   0.065 |  27.2 k |
| LEA58  | 1M      | 55758-7 | 2013 |  549 k |   251.57 |   0.633 |   2.2 k |
| LEA58  | 1M      | 55758-7 | 2019 |  1.0 M |   264.94 |   1.160 |   3.9 k |
| LEA58  | 1M      | 55758-7 | 2020 |  1.1 M |   265.40 |   2.129 |   4.0 k |
| LEA58  | 1M      | 72514-3 | 2013 |  1.4 M |   468.79 |   3.568 |   3.1 k |
| LEA58  | 1M      | 72514-3 | 2019 |  2.8 M |   505.10 |   8.743 |   5.6 k |
| LEA58  | 1M      | 72514-3 | 2020 |  2.9 M |   504.28 |   4.828 |   5.8 k |
| LEA79  | 1M      | 8310-5  | 2013 |   50 k |     3.85 |   0.012 |  13.1 k |
| LEA79  | 1M      | 8310-5  | 2019 |   85 k |     3.99 |   0.016 |  21.3 k |
| LEA79  | 1M      | 8310-5  | 2020 |  273 k |     4.64 |   0.064 |  58.9 k |
| LEA79  | 1M      | 55758-7 | 2013 |  549 k |   136.36 |   0.194 |   4.0 k |
| LEA79  | 1M      | 55758-7 | 2019 |  1.0 M |   138.46 |   0.265 |   7.5 k |
| LEA79  | 1M      | 55758-7 | 2020 |  1.1 M |   138.38 |   0.187 |   7.7 k |
| LEA79  | 1M      | 72514-3 | 2013 |  1.4 M |   255.63 |   1.297 |   5.6 k |
| LEA79  | 1M      | 72514-3 | 2019 |  2.8 M |   262.01 |   0.576 |  10.9 k |
| LEA79  | 1M      | 72514-3 | 2020 |  2.9 M |   266.16 |   5.077 |  11.1 k |
| A5N46  | 1M      | 8310-5  | 2013 |   50 k |     2.84 |   0.027 |  17.8 k |
| A5N46  | 1M      | 8310-5  | 2019 |   85 k |     2.91 |   0.005 |  29.3 k |
| A5N46  | 1M      | 8310-5  | 2020 |  273 k |     3.56 |   0.014 |  76.7 k |
| A5N46  | 1M      | 55758-7 | 2013 |  549 k |   337.73 |   0.167 |   1.6 k |
| A5N46  | 1M      | 55758-7 | 2019 |  1.0 M |   340.76 |   0.366 |   3.1 k |
| A5N46  | 1M      | 55758-7 | 2020 |  1.1 M |   343.58 |   3.412 |   3.1 k |
| A5N46  | 1M      | 72514-3 | 2013 |  1.4 M |   595.07 |   0.210 |   2.4 k |
| A5N46  | 1M      | 72514-3 | 2019 |  2.8 M |   662.32 |   0.099 |   4.3 k |
| A5N46  | 1M      | 72514-3 | 2020 |  2.9 M |   668.22 |   0.441 |   4.4 k |

¹ resources per second

## Category and Date Search

This section evaluates the performance of FHIR Search for selecting Observation resources with a specific category and date.

### Script

The script `category-date-search.sh` is used.

### Counting

| System | Dataset | Code        | Date | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-------------|-----:|-------:|---------:|-------:|--------:|
| LEA47  | 1M      | laboratory  | 2013 | 19.6 M |   194.72 |  1.585 | 100.8 k | 
| LEA47  | 1M      | laboratory  | 2019 | 38.4 M |   204.33 |  0.532 | 187.9 k | 
| LEA47  | 1M      | laboratory  | 2020 | 44.9 M |   205.06 |  0.565 | 219.0 k |
| LEA47  | 1M      | vital-signs | 2013 |  7.6 M |   326.83 |  6.978 |  23.2 k | 
| LEA47  | 1M      | vital-signs | 2019 | 14.3 M |   338.42 |  0.157 |  42.3 k | 
| LEA47  | 1M      | vital-signs | 2020 | 15.8 M |   334.29 |  4.415 |  47.2 k |
| LEA58  | 1M      | laboratory  | 2013 | 19.6 M |   118.38 |  0.677 | 165.8 k | 
| LEA58  | 1M      | laboratory  | 2019 | 38.4 M |   117.87 |  0.465 | 325.8 k | 
| LEA58  | 1M      | laboratory  | 2020 | 44.9 M |   140.11 | 19.633 | 320.5 k |
| LEA58  | 1M      | vital-signs | 2013 |  7.6 M |    43.99 |  0.135 | 172.8 k | 
| LEA58  | 1M      | vital-signs | 2019 | 14.3 M |    45.09 |  0.629 | 317.8 k | 
| LEA58  | 1M      | vital-signs | 2020 | 15.8 M |    44.77 |  0.547 | 352.8 k |
| LEA79  | 1M      | laboratory  | 2013 | 19.6 M |    53.53 |  0.386 | 366.7 k |
| LEA79  | 1M      | laboratory  | 2019 | 38.4 M |    54.43 |  3.032 | 705.5 k |
| LEA79  | 1M      | laboratory  | 2020 | 44.9 M |    52.61 |  0.594 | 853.5 k |
| LEA79  | 1M      | vital-signs | 2013 |  7.6 M |    22.75 |  0.540 | 334.1 k |
| LEA79  | 1M      | vital-signs | 2019 | 14.3 M |    22.92 |  0.962 | 625.1 k |
| LEA79  | 1M      | vital-signs | 2020 | 15.8 M |    22.30 |  0.053 | 708.2 k |
| A5N46  | 1M      | laboratory  | 2013 | 19.6 M |    90.42 |  0.280 | 217.1 k | 
| A5N46  | 1M      | laboratory  | 2019 | 38.4 M |    91.07 |  0.251 | 421.6 k | 
| A5N46  | 1M      | laboratory  | 2020 | 44.9 M |    91.20 |  0.116 | 492.3 k |
| A5N46  | 1M      | vital-signs | 2013 |  7.6 M |    61.77 |  0.655 | 123.1 k | 
| A5N46  | 1M      | vital-signs | 2019 | 14.3 M |    66.35 |  0.400 | 216.0 k | 
| A5N46  | 1M      | vital-signs | 2020 | 15.8 M |    66.28 |  0.570 | 238.3 k |

## Code and Patient Search

This section evaluates the performance of FHIR Search for selecting Observation resources with a specific code for 1000 patients.

### Script

The script `code-patient-search.sh` is used.

### Counting

| System | Dataset | Code    | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      | 8310-5  |    943 |     0.03 |  0.002 |  35.7 k |
| LEA47  | 1M      | 55758-7 |   28 k |     0.10 |  0.003 | 288.1 k |
| LEA47  | 1M      | 72514-3 |  113 k |     0.24 |  0.002 | 478.7 k |
| LEA58  | 1M      | 8310-5  |    943 |     0.03 |  0.002 |  34.4 k |
| LEA58  | 1M      | 55758-7 |   28 k |     0.10 |  0.001 | 275.4 k |
| LEA58  | 1M      | 72514-3 |  113 k |     0.29 |  0.010 | 392.0 k |
| LEA79  | 1M      | 8310-5  |    943 |     0.01 |  0.002 |  73.7 k |
| LEA79  | 1M      | 55758-7 |   28 k |     0.03 |  0.005 |   1.1 M |
| LEA79  | 1M      | 72514-3 |  113 k |     0.06 |  0.006 |   1.8 M |
| A5N46  | 1M      | 8310-5  |    944 |     0.01 |  0.000 |  94.4 k |
| A5N46  | 1M      | 55758-7 |   28 k |     0.02 |  0.005 |   1.4 M |
| A5N46  | 1M      | 72514-3 |  113 k |     0.04 |  0.006 |   2.8 M |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/code-patient-search-download-1M.txt"
  title="Code and Patient Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="250"
  :series="['8310-5', '55758-7', '72514-3']" />

| System | Dataset | Code    | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      | 8310-5  |    943 |     0.07 |  0.000 |  13.5 k |
| LEA47  | 1M      | 55758-7 |   28 k |     0.63 |  0.014 |  44.6 k |
| LEA47  | 1M      | 72514-3 |  113 k |     2.33 |  0.024 |  48.5 k |
| LEA58  | 1M      | 8310-5  |    943 |     0.06 |  0.005 |  14.9 k |
| LEA58  | 1M      | 55758-7 |   28 k |     0.68 |  0.005 |  41.6 k |
| LEA58  | 1M      | 72514-3 |  113 k |     2.16 |  0.065 |  52.4 k |
| LEA79  | 1M      | 8310-5  |    943 |     0.03 |  0.006 |  29.2 k |
| LEA79  | 1M      | 55758-7 |   28 k |     0.18 |  0.018 | 154.7 k |
| LEA79  | 1M      | 72514-3 |  113 k |     0.54 |  0.011 | 209.5 k |
| A5N46  | 1M      | 8310-5  |    944 |     0.03 |  0.002 |  36.3 k |
| A5N46  | 1M      | 55758-7 |   28 k |     0.19 |  0.008 | 147.2 k |
| A5N46  | 1M      | 72514-3 |  113 k |     0.62 |  0.011 | 182.5 k |

¹ resources per second

### Downloading Resources with Subsetting

If only a subset of a resource's information is needed, the `_elements` search parameter can be used to retrieve only specific properties. In this case, `_elements=subject` was used.

| System | Dataset | Code    | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      | 8310-5  |    943 |     0.04 |  0.000 |  23.6 k |
| LEA47  | 1M      | 55758-7 |   28 k |     0.48 |  0.012 |  59.0 k |
| LEA47  | 1M      | 72514-3 |  113 k |     1.63 |  0.000 |  69.4 k |
| LEA58  | 1M      | 8310-5  |    943 |     0.04 |  0.000 |  23.6 k |
| LEA58  | 1M      | 55758-7 |   28 k |     0.48 |  0.016 |  58.6 k |
| LEA58  | 1M      | 72514-3 |  113 k |     1.53 |  0.043 |  73.9 k |
| LEA79  | 1M      | 8310-5  |    943 |     0.02 |  0.002 |  42.9 k |
| LEA79  | 1M      | 55758-7 |   28 k |     0.15 |  0.004 | 188.6 k |
| LEA79  | 1M      | 72514-3 |  113 k |     0.48 |  0.002 | 237.2 k |
| A5N46  | 1M      | 8310-5  |    944 |     0.02 |  0.001 |  57.8 k |
| A5N46  | 1M      | 55758-7 |   28 k |     0.17 |  0.002 | 168.0 k |
| A5N46  | 1M      | 72514-3 |  113 k |     0.57 |  0.018 | 198.0 k |

¹ resources per second

## Multiple Codes and Patient Search

This section evaluates the performance of FHIR Search for selecting Observation and Condition resources with multiple codes for 1000 patients.

The following codes were used:

* 10 LOINC codes from `observation-codes-10.txt`
* 100 LOINC codes from `observation-codes-100.txt`
* 1k SNOMED CT codes from `condition-codes-disease-1k.txt`
* 10k SNOMED CT codes from `condition-codes-disease-10k.txt`

### Script

The script `multiple-codes-patient-search.sh` is used.

### Counting

| System | Dataset | Codes | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|------:|-------:|---------:|-------:|--------:|
| LEA47  | 1M      |    10 |  121 k |     0.30 |  0.004 | 408.8 k |
| LEA47  | 1M      |   100 |  1.1 M |     2.33 |  0.005 | 470.1 k |
| LEA47  | 1M      |    1k |    247 |     2.80 |  0.006 |      88 |
| LEA47  | 1M      |   10k |    1 k |    39.80 |  0.146 |      32 |
| LEA58  | 1M      |    10 |  121 k |     0.31 |  0.011 | 396.5 k |
| LEA58  | 1M      |   100 |  1.1 M |     2.47 |  0.022 | 443.8 k |
| LEA58  | 1M      |    1k |    247 |     2.89 |  0.011 |      85 |
| LEA58  | 1M      |   10k |    1 k |    41.13 |  0.439 |      31 |
| LEA79  | 1M      |    10 |  121 k |     0.09 |  0.004 |   1.3 M |
| LEA79  | 1M      |   100 |  109 k |     0.13 |  0.006 | 823.4 k |
| LEA79  | 1M      |    1k |    247 |     0.08 |  0.002 |   3.1 k |
| LEA79  | 1M      |   10k |    1 k |     1.39 |  0.001 |     909 |
| A5N46  | 1M      |    10 |  121 k |     0.07 |  0.005 |   1.9 M |
| A5N46  | 1M      |   100 |  109 k |     0.10 |  0.005 |   1.1 M |
| A5N46  | 1M      |    1k |    247 |     0.07 |  0.001 |   3.7 k |
| A5N46  | 1M      |   10k |    1 k |     1.08 |  0.002 |   1.2 k |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/multiple-codes-patient-search-download-1M.txt"
  title="Multiple Codes and Patient Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="250"
  :series="['10 codes', '100 codes']" />

| System | Dataset | Codes | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|------:|-------:|---------:|-------:|--------:|
| LEA47  | 1M      |    10 |  121 k |     2.44 |  0.054 |  49.7 k |
| LEA47  | 1M      |   100 |  1.1 M |    21.70 |  0.310 |  50.5 k |
| LEA47  | 1M      |    1k |    247 |     2.81 |  0.016 |      88 |
| LEA47  | 1M      |   10k |    1 k |    40.48 |  0.237 |      31 |
| LEA58  | 1M      |    10 |  121 k |     2.30 |  0.106 |  52.7 k |
| LEA58  | 1M      |   100 |  1.1 M |    20.19 |  0.281 |  54.3 k |
| LEA58  | 1M      |    1k |    247 |     2.88 |  0.042 |      86 |
| LEA58  | 1M      |   10k |    1 k |    40.97 |  0.233 |      31 |
| LEA79  | 1M      |    10 |  121 k |     0.62 |  0.008 | 194.4 k |
| LEA79  | 1M      |   100 |  109 k |     0.91 |  0.012 | 119.6 k |
| LEA79  | 1M      |    1k |    247 |     0.09 |  0.003 |   2.7 k |
| LEA79  | 1M      |   10k |    1 k |     1.43 |  0.004 |     883 |
| A5N46  | 1M      |    10 |  121 k |     0.66 |  0.013 | 184.5 k |
| A5N46  | 1M      |   100 |  109 k |     0.83 |  0.036 | 131.8 k |
| A5N46  | 1M      |    1k |    247 |     0.07 |  0.003 |   3.3 k |
| A5N46  | 1M      |   10k |    1 k |     1.12 |  0.009 |   1.1 k |

¹ resources per second

## Code, Date, and Patient Search

This section evaluates the performance of FHIR Search for selecting Observation resources with a specific code, a specific date, and for 1000 patients.

### Script

The script `code-date-patient-search.sh` is used.

### Counting

| System | Dataset | Code    | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      | 8310-5  |    246 |     0.04 |  0.006 |   6.9 k |
| LEA47  | 1M      | 55758-7 |    3 k |     0.15 |  0.001 |  18.2 k |
| LEA47  | 1M      | 72514-3 |   12 k |     0.43 |  0.009 |  27.9 k |
| LEA79  | 1M      | 8310-5  |    246 |     0.02 |  0.002 |  13.2 k |
| LEA79  | 1M      | 55758-7 |    3 k |     0.09 |  0.003 |  29.9 k |
| LEA79  | 1M      | 72514-3 |   12 k |     0.26 |  0.002 |  45.9 k |
| A5N46  | 1M      | 8310-5  |    246 |     0.02 |  0.000 |  16.1 k |
| A5N46  | 1M      | 55758-7 |    3 k |     0.08 |  0.002 |  36.2 k |
| A5N46  | 1M      | 72514-3 |   12 k |     0.20 |  0.002 |  58.4 k |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/code-date-patient-search-download-1M.txt"
  title="Code, Date, and Patient Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="50"
  :series="['8310-5', '55758-7', '72514-3']" />

| System | Dataset | Code    | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      | 8310-5  |    246 |     0.04 |  0.000 |   6.2 k |
| LEA47  | 1M      | 55758-7 |    3 k |     0.24 |  0.005 |  11.6 k |
| LEA47  | 1M      | 72514-3 |   12 k |     0.65 |  0.017 |  18.3 k |
| LEA79  | 1M      | 8310-5  |    246 |     0.03 |  0.002 |   7.9 k |
| LEA79  | 1M      | 55758-7 |    3 k |     0.12 |  0.006 |  22.8 k |
| LEA79  | 1M      | 72514-3 |   12 k |     0.35 |  0.008 |  33.7 k |
| A5N46  | 1M      | 8310-5  |    246 |     0.02 |  0.002 |  11.0 k |
| A5N46  | 1M      | 55758-7 |    3 k |     0.12 |  0.007 |  24.0 k |
| A5N46  | 1M      | 72514-3 |   12 k |     0.29 |  0.007 |  40.6 k |

¹ resources per second

### Downloading Resources with Subsetting

If only a subset of a resource's information is needed, the `_elements` search parameter can be used to retrieve only specific properties. In this case, `_elements=subject` was used.

| System | Dataset | Code    | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA47  | 1M      | 8310-5  |    246 |     0.03 |  0.000 |   8.2 k |
| LEA47  | 1M      | 55758-7 |    3 k |     0.19 |  0.005 |  14.6 k |
| LEA47  | 1M      | 72514-3 |   12 k |     0.61 |  0.016 |  19.6 k |
| LEA79  | 1M      | 8310-5  |    246 |     0.02 |  0.001 |  10.4 k |
| LEA79  | 1M      | 55758-7 |    3 k |     0.11 |  0.000 |  25.0 k |
| LEA79  | 1M      | 72514-3 |   12 k |     0.34 |  0.003 |  35.2 k |
| A5N46  | 1M      | 8310-5  |    246 |     0.02 |  0.001 |  15.7 k |
| A5N46  | 1M      | 55758-7 |    3 k |     0.10 |  0.001 |  27.6 k |
| A5N46  | 1M      | 72514-3 |   12 k |     0.28 |  0.002 |  42.0 k |

¹ resources per second

## Simple Date Search

This section evaluates the performance of FHIR Search for selecting Observation resources with a specific effective month.

### Script

The script `simple-date-search.sh` is used.

### Counting

| System | Dataset | Month   | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 2013-06 |  4.1 M |     3.39 |  0.068 |   1.2 M |
| LEA79  | 1M      | 2019-06 |  4.9 M |     4.01 |  0.062 |   1.2 M |
| A5N46  | 1M      | 2013-06 |  4.1 M |     1.98 |  0.323 |   2.1 M |
| A5N46  | 1M      | 2019-06 |  4.9 M |     2.06 |  0.024 |   2.4 M |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/simple-date-search-download-1M.txt"
  title="Simple Date Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="300"
  :series="['2013-06', '2019-06']" />

| System | Dataset | Month   | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 2013-06 |  4.1 M |    16.72 |  0.484 | 244.4 k |
| LEA79  | 1M      | 2019-06 |  4.9 M |    19.38 |  0.151 | 253.1 k |
| A5N46  | 1M      | 2013-06 |  4.1 M |    17.11 |  0.190 | 238.8 k |
| A5N46  | 1M      | 2019-06 |  4.9 M |    21.33 |  0.109 | 230.0 k |

¹ resources per second

### Downloading Resources with Subsetting

If only a subset of a resource's information is needed, the `_elements` search parameter can be used to retrieve only specific properties. In this case, `_elements=subject` was used.

| System | Dataset | Month   | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|---------|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 2013-06 |  4.1 M |    10.28 |  0.010 | 397.4 k |
| LEA79  | 1M      | 2019-06 |  4.9 M |    12.21 |  0.036 | 401.7 k |
| A5N46  | 1M      | 2013-06 |  4.1 M |    15.90 |  0.018 | 257.0 k |
| A5N46  | 1M      | 2019-06 |  4.9 M |    18.65 |  0.023 | 263.0 k |

¹ resources per second

## Multiple Dates Search

This section evaluates the performance of FHIR Search for selecting Observation resources with one of two effective dates, six years apart.

### Script

The script `multiple-dates-search.sh` is used.

### Counting

| System | Dataset | Dates                 | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-----------------------|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 2013-06-03,2019-06-03 |  297 k |     0.25 |  0.003 |   1.2 M |
| A5N46  | 1M      | 2013-06-03,2019-06-03 |  297 k |     0.17 |  0.004 |   1.7 M |

¹ resources per second

### Downloading Resources

| System | Dataset | Dates                 | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|-----------------------|-------:|---------:|-------:|--------:|
| LEA79  | 1M      | 2013-06-03,2019-06-03 |  297 k |     1.54 |  0.010 | 192.8 k |
| A5N46  | 1M      | 2013-06-03,2019-06-03 |  297 k |     1.33 |  0.040 | 222.5 k |

¹ resources per second

## Patient Date Search

This section evaluates the performance of FHIR Search for selecting Patient resources with a specific birth date.

### Script

The script `patient-date-search.sh` is used.

### Counting

| System | Dataset | Date         | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|--------------|-------:|---------:|-------:|--------:|
| LEA58  | 1M      | gt1998-04-10 |  227 k |     1.08 |  0.015 | 210.8 k |
| LEA58  | 1M      | ge1998-04-10 |  227 k |     1.16 |  0.023 | 196.1 k |
| LEA58  | 1M      | lt1998-04-10 |  773 k |     3.22 |  0.064 | 240.1 k |
| LEA58  | 1M      | le1998-04-10 |  773 k |     3.24 |  0.071 | 238.5 k |
| LEA79  | 1M      | gt1998-04-10 |  227 k |     0.41 |  0.003 | 557.0 k |
| LEA79  | 1M      | ge1998-04-10 |  227 k |     0.43 |  0.004 | 533.4 k |
| LEA79  | 1M      | lt1998-04-10 |  773 k |     0.53 |  0.005 |   1.5 M |
| LEA79  | 1M      | le1998-04-10 |  773 k |     0.74 |  0.002 |   1.0 M |
| A5N46  | 1M      | gt1998-04-10 |  227 k |     0.30 |  0.002 | 751.3 k |
| A5N46  | 1M      | ge1998-04-10 |  227 k |     0.32 |  0.005 | 708.6 k |
| A5N46  | 1M      | lt1998-04-10 |  773 k |     0.33 |  0.004 |   2.4 M |
| A5N46  | 1M      | le1998-04-10 |  773 k |     0.55 |  0.014 |   1.4 M |

¹ resources per second

### Downloading Resources

<BarChart src="fhir-search/chart-data/patient-date-search-download-1M.txt"
  title="Patient Date Search - Download - Dataset 1M"
  x-label="System" :x-col="2"
  y-label="Resources/s" :y-col="4" :y-max="150"
  :series="['gt', 'ge', 'lt', 'le']" />

| System | Dataset | Date         | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|--------------|-------:|---------:|-------:|--------:|
| LEA58  | 1M      | gt1998-04-10 |  227 k |     9.87 |  0.009 |  23.0 k |
| LEA58  | 1M      | ge1998-04-10 |  227 k |     9.86 |  0.052 |  23.0 k |
| LEA58  | 1M      | lt1998-04-10 |  773 k |    36.55 |  0.178 |  21.1 k |
| LEA58  | 1M      | le1998-04-10 |  773 k |    35.91 |  0.274 |  21.5 k |
| LEA79  | 1M      | gt1998-04-10 |  227 k |     2.20 |  0.152 | 103.2 k |
| LEA79  | 1M      | ge1998-04-10 |  227 k |     2.26 |  0.177 | 100.8 k |
| LEA79  | 1M      | lt1998-04-10 |  773 k |     6.73 |  0.182 | 114.7 k |
| LEA79  | 1M      | le1998-04-10 |  773 k |     6.73 |  0.090 | 114.8 k |
| A5N46  | 1M      | gt1998-04-10 |  227 k |     1.88 |  0.024 | 121.3 k |
| A5N46  | 1M      | ge1998-04-10 |  227 k |     1.89 |  0.033 | 120.5 k |
| A5N46  | 1M      | lt1998-04-10 |  773 k |     6.11 |  0.064 | 126.5 k |
| A5N46  | 1M      | le1998-04-10 |  773 k |     6.12 |  0.060 | 126.2 k |

¹ resources per second

### Downloading Resources with Subsetting

If only a subset of a resource's information is needed, the `_elements` search parameter can be used to retrieve only specific properties. In this case, `_elements=id` was used.

| System | Dataset | Date         | # Hits | Time (s) | StdDev | Res/s ¹ |
|--------|---------|--------------|-------:|---------:|-------:|--------:|
| LEA58  | 1M      | gt1998-04-10 |  227 k |     4.29 |  0.057 |  53.0 k |
| LEA58  | 1M      | ge1998-04-10 |  227 k |     4.18 |  0.082 |  54.4 k |
| LEA58  | 1M      | lt1998-04-10 |  773 k |    13.73 |  0.102 |  56.2 k |
| LEA58  | 1M      | le1998-04-10 |  773 k |    13.83 |  0.067 |  55.8 k |
| LEA79  | 1M      | gt1998-04-10 |  227 k |     0.93 |  0.048 | 245.1 k |
| LEA79  | 1M      | ge1998-04-10 |  227 k |     0.98 |  0.067 | 231.9 k |
| LEA79  | 1M      | lt1998-04-10 |  773 k |     2.48 |  0.236 | 312.1 k |
| LEA79  | 1M      | le1998-04-10 |  773 k |     2.34 |  0.132 | 330.6 k |
| A5N46  | 1M      | gt1998-04-10 |  227 k |     1.22 |  0.037 | 185.8 k |
| A5N46  | 1M      | ge1998-04-10 |  227 k |     1.21 |  0.030 | 188.0 k |
| A5N46  | 1M      | lt1998-04-10 |  773 k |     3.43 |  0.029 | 225.5 k |
| A5N46  | 1M      | le1998-04-10 |  773 k |     3.52 |  0.014 | 219.2 k |

¹ resources per second

## Used Dataset

The dataset was generated with Synthea v3.1.1. The resource generation process is described [here](synthea/README.md).

## Controlling and Monitoring the Caches

Blaze uses two caches to speed up FHIR Search. The resource cache holds the contents of resources and the resource handle cache holds the resource handles a search looks up for each of its hits.

The size of the resource cache can be set with the [`DB_RESOURCE_CACHE_SIZE_RATIO`](../deployment/environment-variables.md#db-resource-cache-size-ratio) environment variable and the size of the resource handle cache with the [`DB_RESOURCE_HANDLE_CACHE_SIZE_RATIO`](../deployment/environment-variables.md#db-resource-handle-cache-size-ratio) environment variable. Both specify the ratio of JVM heap size that is allocated to the cache. Together, both caches take at most 0.8 of the JVM heap.

### Monitoring 

Blaze exposes a Prometheus monitoring endpoint on port 8081 by default. The ideal setup is to connect a Prometheus instance to it and use Grafana for visualization. However, for simple, ad-hoc queries about the current state of Blaze, `curl` and `grep` are sufficient.

#### Java Heap Size

The bytes currently used by the various generations of the Java heap are provided by the `jvm_memory_pool_bytes_used` metric. Of these, the `G1 Old Gen` is the most important, as cached resources are stored there. The following command fetches all metrics and filters for the relevant line:

```sh
curl -s http://localhost:8081/metrics | grep jvm_memory_pool_bytes_used | grep Old
jvm_memory_pool_bytes_used{pool="G1 Old Gen",} 8.325004288E9
```

Here, the value `8.325004288E9` is in bytes, and `E9` indicates gigabytes. This shows 8.3 GB of the old generation are in use, which constitutes most of the total heap size. If Blaze were configured with a maximum heap size of 10 GB, this usage would be within a healthy upper limit.

#### Resource Cache

Cache metrics are available under keys starting with `blaze_cache`. Among these is the `resource-cache`. These metrics can be difficult to interpret without a Prometheus/Grafana infrastructure because they are counters that accumulate since Blaze was started. Therefore, after a long runtime, it is necessary to calculate relative differences. However, shortly after Blaze starts, the absolute numbers are very useful on their own.

```sh
curl -s http://localhost:8081/metrics | grep blaze_cache | grep resource-cache
blaze_cache_hits_total{name="resource-cache",} 869000.0
blaze_cache_misses_total{name="resource-cache",} 13214.0
blaze_cache_load_successes_total{name="resource-cache",} 13214.0
blaze_cache_load_failures_total{name="resource-cache",} 0.0
blaze_cache_load_seconds_total{name="resource-cache",} 234.418864426
blaze_cache_evictions_total{name="resource-cache",} 0.0
blaze_cache_estimated_size{name="resource-cache",} 13214.0
```

The number of evictions is a key metric here. As long as the number of evictions is zero, the resource cache has not overflowed. FHIR Search inserts only the resources of the first page into the resource cache. The following pages use the resources already in the cache, but don't insert the ones they have to load, so that downloading a large search result doesn't evict the resources other queries need. The pages of the history interactions behave the same. CQL queries, however, insert every resource they load. So the goal should be for most CQL queries to fit within the resource cache. If the number of resources in a single CQL query exceeds the cache size, the cache will be evicted and refilled during that query. This is especially problematic for repeated queries, as resources needed at the beginning of the query will no longer be in the cache after it is refilled. Therefore, a cache size smaller than what is required for a single CQL query offers no performance benefit for it.

#### Resource Handle Cache

The metrics of the resource handle cache have the name `resource-handle-cache`:

```sh
curl -s http://localhost:8081/metrics | grep blaze_cache | grep resource-handle-cache
blaze_cache_hits_total{name="resource-handle-cache",} 2.5873046E7
blaze_cache_misses_total{name="resource-handle-cache",} 2421337.0
blaze_cache_load_successes_total{name="resource-handle-cache",} 0.0
blaze_cache_load_failures_total{name="resource-handle-cache",} 0.0
blaze_cache_load_seconds_total{name="resource-handle-cache",} 0.0
blaze_cache_evictions_total{name="resource-handle-cache",} 0.0
blaze_cache_estimated_size{name="resource-handle-cache",} 1176455.0
```

Every lookup of a resource handle counts as either a hit or a miss. The load metrics stay at zero, because the cache doesn't load handles itself. Instead, a handle is inserted only on its second miss, so that a single scan over more resources than the cache can hold doesn't evict the handles that other queries need. The [Resource Handle Cache](../implementation/database.md#resource-handle-cache) section of the database implementation describes the details.

The estimated size is the number of handles in the cache. A handle takes about 220 bytes with resource ids of 16 chars, or about 280 bytes with a JVM heap size of 32 GiB or more. So with the default ratio of 0.1 and a JVM heap size of 24 GiB, the cache holds about 12 million handles.

As with the resource cache, evictions show that the cache is full. Unlike the resource cache, a full resource handle cache still helps, because it keeps the handles that are looked up repeatedly. If the cache evicts handles and the number of misses grows as fast as the number of hits, the handles that the queries need repeatedly don't fit into the cache. In that case, a higher ratio helps, as long as the JVM heap has room for it.

[1]: <https://www.hl7.org/fhir/search.html#elements>
