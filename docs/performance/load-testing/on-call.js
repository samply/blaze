import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { fail, sleep } from 'k6';

// Load test of the doctors on call example. Changes arrive at random times,
// regardless of how fast Blaze answers (open load model). A change toggles one
// of 50 doctors selected at random. It consists of a lookup and a conditional
// write, and starts again immediately after a conflict.
//
// One execution measures one of both ways to keep somebody on call, that are
// described in docs/consistency.md, at one rate. So no measurement is affected
// by a previous one. See on-call.sh, which executes this script for all of them.

const base = __ENV.BASE || 'http://localhost:8080/fhir';
const duration = Number(__ENV.DURATION || 30);

// The duration of the warm-up in seconds.
const warmup = Number(__ENV.WARMUP || 20);

// The way to measure, either group or roles.
const way = __ENV.WAY;

// The number of changes that arrive per second.
const rate = Number(__ENV.RATE);

// The file the result is written to. Without it, the result is written to stdout.
const resultFile = __ENV.RESULT_FILE;

// The version the server under test is expected to report. Optional, but when
// it is set, a different version fails the test.
const expectedVersion = __ENV.VERSION;

// The maximum number of changes in progress. Further ones are dropped, because k6
// needs memory for each of them. This happens only on overload.
const maxWaiting = Number(__ENV.MAX_WAITING || 1000);
const doctors = 50;

if (!['group', 'roles'].includes(way)) {
	fail(`WAY has to be group or roles but was ${way}`);
}

if (!(rate > 0)) {
	fail(`RATE has to be a positive number but was ${__ENV.RATE}`);
}

const attempts = new Counter('attempts');
const accepted = new Counter('accepted');
const errors = new Counter('errors');
const time = new Trend('time', true);

export const options = {
	setupTimeout: '300s',
	insecureSkipTLSVerify: true,
	summaryTrendStats: ['med', 'p(95)', 'p(99)'],
	scenarios: {
		// A few clients without a pause, each with its own doctors, so that there
		// are no conflicts. At the rate measured, an overload could start already in
		// the warm-up and last into the measurement.
		warmup: {
			executor: 'constant-vus',
			exec: 'warmUp',
			vus: 8,
			duration: `${warmup}s`,
			gracefulStop: '0s'
		},
		measurement: {
			executor: 'constant-arrival-rate',
			rate,
			timeUnit: '1s',
			startTime: `${warmup + 1}s`,
			duration: `${duration}s`,
			gracefulStop: '0s',
			preAllocatedVUs: Math.min(2 * rate, maxWaiting),
			maxVUs: maxWaiting
		}
	}
};

function params(name, headers = {}) {
	return {
		headers: Object.assign({ 'Accept': 'application/fhir+json', 'Content-Type': 'application/fhir+json' }, headers),
		tags: { name }
	};
}

const etag = (resource) => `W/"${resource.meta.versionId}"`;

// All resources of a group of doctors have IDs that start with `prefix`.

function group(id, members) {
	return {
		resourceType: 'Group', id, type: 'practitioner', actual: true,
		member: members.map((reference) => ({ entity: { reference } }))
	};
}

function role(prefix, doctor, active) {
	return { resourceType: 'PractitionerRole', id: `${prefix}-${doctor}`, active, identifier: [{ value: prefix }] };
}

function put(resource, ifMatch) {
	const request = { method: 'PUT', url: `${resource.resourceType}/${resource.id}` };
	if (ifMatch) request.ifMatch = ifMatch;
	return { resource, request };
}

function transact(entry) {
	return http.post(base, JSON.stringify({ resourceType: 'Bundle', type: 'transaction', entry }), params('transaction'));
}

function read(path) {
	const resp = http.get(`${base}/${path}`, params('lookup'));
	return resp.status === 200 ? resp.json() : null;
}

// Each of the following returns the status of the write or 0 if the lookup failed.

function changeGroup(prefix, doctor) {
	const current = read(`Group/${prefix}`);
	if (!current) return 0;
	const reference = `Practitioner/${prefix}-${doctor}`;
	const members = current.member.map((m) => m.entity.reference);
	const changed = members.includes(reference) ? members.filter((m) => m !== reference) : members.concat(reference);
	return http.put(`${base}/Group/${prefix}`, JSON.stringify(group(prefix, changed)), params('update', { 'If-Match': etag(current) })).status;
}

function changeRoles(prefix, doctor) {
	const bundle = read(`PractitionerRole?identifier=${prefix}&active=true&_count=${doctors}`);
	if (!bundle) return 0;
	const id = `${prefix}-${doctor}`;
	const onCall = (bundle.entry || []).map((e) => e.resource);
	const own = onCall.find((r) => r.id === id);
	if (own) {
		const others = onCall.filter((r) => r.id !== id);
		const other = others[Math.floor(Math.random() * others.length)];
		return transact([
			put(role(prefix, doctor, false), etag(own)),
			put(role(prefix, other.id.slice(prefix.length + 1), true), etag(other))
		]).status;
	}
	const current = read(`PractitionerRole/${id}`);
	if (!current) return 0;
	// went on call since the search, so start again
	if (current.active) return 412;
	return transact([put(role(prefix, doctor, true), etag(current))]).status;
}

const change = { group: changeGroup, roles: changeRoles }[way];

// Creates the doctors with the given prefix, half of whom are on call.
function createDoctors(prefix) {
	const ids = Array.from({ length: doctors }, (_, doctor) => doctor);
	const onCall = (doctor) => doctor % 2 === 0;
	const resp = transact([
		...ids.map((doctor) => put({ resourceType: 'Practitioner', id: `${prefix}-${doctor}` })),
		...ids.map((doctor) => put(role(prefix, doctor, onCall(doctor)))),
		put(group(prefix, ids.filter(onCall).map((doctor) => `Practitioner/${prefix}-${doctor}`)))
	]);

	if (resp.status !== 200) fail(`non 200 response code ${resp.status} while creating the resources of ${prefix}`);
}

const randomDoctor = () => Math.floor(Math.random() * doctors);

export function setup() {
	const version = read('metadata?_elements=software').software.version;

	if (expectedVersion && version !== expectedVersion) {
		fail(`expected Blaze ${expectedVersion} but the server reports ${version}`);
	}

	console.log(`testing ${way} with ${rate} changes/s against Blaze ${version}`);

	const prefix = `on-call-${Date.now()}`;
	createDoctors(prefix);
	return { version, prefix };
}

export function warmUp({ prefix }) {
	const ownPrefix = `${prefix}-${exec.vu.idInTest}`;
	if (exec.vu.iterationInScenario === 0) createDoctors(ownPrefix);
	change(ownPrefix, randomDoctor());
}

export default function ({ prefix }) {
	const doctor = randomDoctor();

	// k6 starts the iterations at regular intervals. A random delay of up to one
	// second makes the arrivals random.
	sleep(Math.random());

	const start = Date.now();
	for (;;) {
		const status = change(prefix, doctor);
		attempts.add(1);
		if (status === 200) {
			accepted.add(1);
			time.add(Date.now() - start);
			return;
		}
		if (status !== 412) {
			errors.add(1);
			return;
		}
	}
}

const header = 'way,changes_per_s,accepted_per_s,attempts,errors,med_ms,p95_ms,p99_ms,version\n';

// The attempts and times are infinite if no change was accepted.
export function handleSummary({ metrics, setup_data: { version } }) {
	const count = (name) => (metrics[name] ? metrics[name].values.count : 0);
	const times = count('accepted')
		? metrics.time.values
		: { med: Infinity, 'p(95)': Infinity, 'p(99)': Infinity };
	const line = [
		way, rate, count('accepted') / duration, count('attempts') / count('accepted'),
		count('errors'), times.med, times['p(95)'], times['p(99)'], version
	].join(',') + '\n';

	return { [resultFile || 'stdout']: header + line };
}
