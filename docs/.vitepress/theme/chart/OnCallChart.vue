<script setup lang="ts">
import { computed } from "vue";
import ChartFrame from "./ChartFrame.vue";
import LineSeries from "./LineSeries.vue";
import { content } from "./data";
import { levelsOf, overloaded, parse } from "./on-call";
import {
  type Curve,
  gutter,
  HEIGHT,
  logAxis,
  place,
  scale,
  tick,
  ticks,
  WIDTH,
} from "./plot";

const props = withDefaults(
  defineProps<{
    /** Result file, relative to `docs/performance`. */
    src: string;
    title: string;
    metric?: "accepted" | "time";
  }>(),
  { metric: "accepted" },
);

interface Series {
  name: string;
  color: string;
  dashed?: boolean;
  /** Whether the data points are marked. */
  marker?: boolean;
  points: { rate: number; value: number }[];
}

// Both axes of the accepted changes have the same range, so that the line of all
// arriving changes is the diagonal. The range is fixed for all systems.
const ACCEPTED_AXIS = logAxis(5, 1000, [5, 10, 20, 50, 100, 200, 500, 1000]);

const X_LABEL = "Changes Arriving per Second";

const levels = computed(() => parse(content(props.src)));

const ways = computed(() => [
  {
    name: "Group",
    color: "var(--blaze-chart-line-y1)",
    levels: levelsOf(levels.value, "group"),
  },
  {
    name: "PractitionerRoles",
    color: "var(--blaze-chart-line-y2-2)",
    levels: levelsOf(levels.value, "roles"),
  },
]);

const series = computed<Series[]>(() => {
  if (props.metric === "accepted") {
    return [
      {
        name: "All Arriving",
        color: "var(--blaze-chart-line-reference)",
        dashed: true,
        marker: false,
        points: [ACCEPTED_AXIS.min, ACCEPTED_AXIS.max].map((rate) => ({
          rate,
          value: rate,
        })),
      },
      ...ways.value.map(({ name, color, levels }) => ({
        name,
        color,
        points: levels.map(({ rate, accepted }) => ({ rate, value: accepted })),
      })),
    ];
  }
  // The times of an overload depend on the number of changes allowed to be in
  // progress, so the curves end before it.
  return ways.value.flatMap(({ name, color, levels: all }) => {
    const levels = all.filter((level) => !overloaded(level));
    return [
      {
        name: `${name} · Median`,
        color,
        points: levels.map(({ rate, median }) => ({ rate, value: median })),
      },
      {
        name: `${name} · P99`,
        color,
        dashed: true,
        points: levels.map(({ rate, p99 }) => ({ rate, value: p99 })),
      },
    ];
  });
});

const yLabel = computed(() =>
  props.metric === "accepted"
    ? "Changes Accepted per Second"
    : "Time until Accepted (ms)",
);

const xAxis = computed(() => {
  if (props.metric === "accepted") {
    return ACCEPTED_AXIS;
  }
  const rates = ways.value[0].levels.map((level) => level.rate);
  return logAxis(Math.min(...rates), Math.max(...rates), rates);
});

// The axis is fixed, so that the charts of all systems can be compared.
const yAxis = computed(() =>
  props.metric === "accepted"
    ? ACCEPTED_AXIS
    : logAxis(0.5, 1000, [1, 10, 100, 1000]),
);

const xTicks = computed(() => ticks(xAxis.value));
const yTicks = computed(() => ticks(yAxis.value));

const plot = computed(() => ({
  top: 30,
  left: gutter(yTicks.value, yLabel.value),
  right: WIDTH - 20,
  bottom: HEIGHT - 50,
}));

const x = computed(() =>
  scale(xAxis.value, plot.value.left, plot.value.right, true),
);
const y = computed(() =>
  scale(yAxis.value, plot.value.bottom, plot.value.top, true),
);

const unit = computed(() => (props.metric === "accepted" ? "/s" : " ms"));

const curves = computed<Curve[]>(() =>
  series.value.map(({ name, color, dashed, marker, points }) => ({
    name,
    color,
    dashed,
    marker,
    points: points.map(({ rate, value }) => ({
      cx: x.value(rate),
      cy: y.value(value),
      label: `${X_LABEL} ${rate} · ${name}: ${tick(Math.round(value * 10) / 10)}${unit.value}`,
    })),
  })),
);

// A marker would cover the dashes, which tell the median from the P99.
const legend = computed(() =>
  curves.value.map(({ name, color, dashed }) => ({
    name,
    color,
    shape: "line" as const,
    dashed,
    marker: false,
  })),
);

const description = computed(() =>
  [
    `Line chart. ${props.title}.`,
    `${X_LABEL} from ${tick(xAxis.value.min)} to ${tick(xAxis.value.max)}.`,
    `${yLabel.value}: ${series.value.map(({ name }) => name).join(", ")}.`,
  ].join(" "),
);
</script>

<template>
  <ChartFrame
    :title="title"
    :description="description"
    :plot="plot"
    :x-ticks="place(xTicks, x)"
    :y-ticks="place(yTicks, y)"
    :x-label="X_LABEL"
    :y-label="yLabel"
    :legend="legend"
  >
    <LineSeries :curves="curves" />
  </ChartFrame>
</template>
