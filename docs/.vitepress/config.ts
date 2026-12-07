import { defineConfig } from "vitepress";
import { withMermaid } from "vitepress-plugin-mermaid";

const currentVersion = process.env.VITE_LATEST_RELEASE || "local";
const currentYear = new Date().getFullYear();
const base = process.env.DOCS_BASE || "";

const config = defineConfig({
  title: "Blaze",
  description: "Blaze FHIR Server Documentation",
  head: [
    [
      "link",
      { rel: "icon", type: "image/svg+xml", href: base + "/favicon.svg" },
    ],
  ],

  base: base,
  lastUpdated: true,
  vite: {
    optimizeDeps: {
      // mermaid imports CommonJS modules, like fastdom, that the dev server
      // can only serve after pre-bundling
      include: ["mermaid"],
    },
  },

  themeConfig: {
    logo: {
      light: "/blaze-logo.svg",
      dark: "/blaze-logo-bright.svg",
    },
    siteTitle: false,

    editLink: {
      pattern: "https://github.com/samply/blaze/edit/main/docs/:path",
      text: "Edit this page on GitHub",
    },

    socialLinks: [{ icon: "github", link: "https://github.com/samply/blaze" }],

    footer: {
      message:
        'Released under the <a href="https://www.apache.org/licenses/LICENSE-2.0">Apache License 2.0</a>',
      copyright: `Copyright 2019 - ${currentYear} The Samply Community • Circuit icons created by <a href="https://www.flaticon.com/free-icons/circuit" title="circuit icons">Eucalyp - Flaticon</a>`,
    },

    search: {
      provider: "local",
    },

    outline: {
      level: [2, 3],
    },

    nav: [
      { text: "Home", link: "/" },
      // The guide isn't a VitePress page, so target bypasses the router.
      {
        text: "Implementation Guide",
        link: "/fhir/en/index.html",
        target: "_self",
      },
      {
        text: `${currentVersion}`,
        items: [
          {
            text: "Changelog",
            link: "https://github.com/samply/blaze/blob/main/CHANGELOG.md",
          },
          {
            text: "Development",
            link: "https://github.com/samply/blaze/blob/main/DEVELOPMENT.md",
          },
        ],
      },
    ],

    sidebar: [
      {
        text: "FHIR API",
        items: [
          { text: "Overview", link: "/api" },
          { text: "Preferences", link: "/api/prefer" },
          {
            text: "Interactions",
            items: [
              {
                text: "Instance Level",
                collapsed: true,
                items: [
                  { text: "Read", link: "/api/interaction/read" },
                  { text: "Versioned Read", link: "/api/interaction/vread" },
                  { text: "Update", link: "/api/interaction/update" },
                  { text: "Delete", link: "/api/interaction/delete" },
                  {
                    text: "Delete History",
                    link: "/api/interaction/delete-history",
                  },
                  {
                    text: "Delete History Version",
                    link: "/api/interaction/delete-history-version",
                  },
                  {
                    text: "History",
                    link: "/api/interaction/history-instance",
                  },
                ],
              },
              {
                text: "Type Level",
                collapsed: true,
                items: [
                  { text: "Create", link: "/api/interaction/create" },
                  { text: "Delete", link: "/api/interaction/delete-type" },
                  { text: "Search", link: "/api/interaction/search-type" },
                  { text: "History", link: "/api/interaction/history-type" },
                ],
              },
              {
                text: "System Level",
                collapsed: true,
                items: [
                  {
                    text: "Capabilities",
                    link: "/api/interaction/capabilities",
                  },
                  { text: "Transaction", link: "/api/interaction/transaction" },
                  { text: "Batch", link: "/api/interaction/batch" },
                  { text: "Search", link: "/api/interaction/search-system" },
                  { text: "History", link: "/api/interaction/history-system" },
                ],
              },
            ],
          },
          {
            text: "Operations",
            items: [
              {
                text: "System",
                collapsed: true,
                items: [
                  { text: "$compact", link: "/api/operation/compact" },
                  { text: "$cql", link: "/api/operation/cql" },
                  { text: "$disk-perf", link: "/api/operation/disk-perf" },
                  { text: "$totals", link: "/api/operation/totals" },
                ],
              },
              {
                text: "CodeSystem",
                collapsed: true,
                items: [
                  {
                    text: "$lookup",
                    link: "/api/operation/code-system-lookup",
                  },
                  {
                    text: "$validate-code",
                    link: "/api/operation/code-system-validate-code",
                  },
                ],
              },
              {
                text: "Measure",
                collapsed: true,
                items: [
                  {
                    text: "$evaluate-measure",
                    link: "/api/operation/measure-evaluate-measure",
                  },
                ],
              },
              {
                text: "Patient",
                collapsed: true,
                items: [
                  {
                    text: "$everything",
                    link: "/api/operation/patient-everything",
                  },
                  { text: "$purge", link: "/api/operation/patient-purge" },
                ],
              },
              {
                text: "Resource",
                collapsed: true,
                items: [{ text: "$graph", link: "/api/operation/graph" }],
              },
              {
                text: "ValueSet",
                collapsed: true,
                items: [
                  { text: "$expand", link: "/api/operation/value-set-expand" },
                  {
                    text: "$validate-code",
                    link: "/api/operation/value-set-validate-code",
                  },
                ],
              },
            ],
          },
        ],
      },
      {
        text: "Admin API",
        items: [{ text: "Overview", link: "/api/admin" }],
      },
      {
        text: "CQL Queries",
        items: [
          { text: "via blazectl", link: "/cql-queries/blazectl" },
          { text: "via API", link: "/cql-queries/api" },
          { text: "Conformance", link: "/conformance/cql" },
        ],
      },
      {
        text: "Terminology Service",
        items: [
          { text: "Overview", link: "/terminology-service" },
          { text: "FHIR", link: "/terminology-service/fhir" },
          { text: "LOINC", link: "/terminology-service/loinc" },
          { text: "SNOMED CT", link: "/terminology-service/snomed-ct" },
          { text: "UCUM", link: "/terminology-service/ucum" },
          { text: "VCL", link: "/terminology-service/vcl" },
          { text: "Validation", link: "/terminology-service/validation" },
          { text: "Conformance", link: "/terminology-service/conformance" },
        ],
      },
      {
        text: "Validation",
        items: [
          { text: "Overview", link: "/validation/" },
          { text: "External Validator", link: "/validation/external-validator" },
        ],
      },
      {
        text: "Usage",
        items: [
          {
            text: "Web Frontend",
            link: "/frontend",
            items: [{ text: "Databases", link: "/frontend/databases" }],
          },
          { text: "Importing Data", link: "/importing-data" },
          { text: "Sync Data", link: "/data-sync" },
          { text: "Conformance", link: "/conformance" },
          { text: "Tooling", link: "/tooling" },
        ],
      },
      {
        text: "Deployment",
        items: [
          { text: "Overview", link: "/deployment" },
          { text: "Full Standalone", link: "/deployment/full-standalone" },
          {
            text: "Standalone Backend Only",
            link: "/deployment/standalone-backend",
          },
          {
            text: "Distributed Backend Only",
            link: "/deployment/distributed-backend",
          },
          { text: "Configuration", link: "/deployment/environment-variables" },
          {
            text: "Production Configuration",
            link: "/production-configuration",
          },
          { text: "Authentication", link: "/authentication" },
          { text: "Monitoring", link: "/monitoring" },
        ],
      },
      {
        text: "Performance",
        items: [
          { text: "CQL", link: "/performance/cql" },
          { text: "FHIR Search", link: "/performance/fhir-search" },
          { text: "Load Testing", link: "/performance/load-testing" },
          { text: "Disk I/O", link: "/performance/disk-perf" },
          { text: "Import", link: "/performance/import" },
          { text: "Patient Purge", link: "/performance/patient-purge" },
          {
            text: "Terminology Service",
            link: "/performance/terminology-service",
          },
          { text: "Profiling", link: "/performance/profiling" },
        ],
      },
      {
        text: "Deep Dive",
        items: [
          { text: "Architecture", link: "/architecture" },
          {
            text: "Implementation",
            items: [
              { text: "API", link: "/implementation/api" },
              { text: "Database", link: "/implementation/database" },
              {
                text: "FHIR Data Model",
                link: "/implementation/fhir-data-model",
              },
              { text: "CQL", link: "/implementation/cql" },
              { text: "Frontend", link: "/implementation/frontend" },
            ],
          },
        ],
      },
      {
        text: "Contributing",
        items: [
          {
            text: "AI-Assisted Contributions",
            link: "/contributing#ai-assisted-contributions",
          },
        ],
      },
    ],
  },
});

export default withMermaid(config);
