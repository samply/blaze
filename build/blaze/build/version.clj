(ns blaze.build.version
  "Derives the version of a build from the release tags of the Git history.

  The version of a commit with a release tag like `v1.15.0-alpha.2` is the tag
  without its leading `v`. Every other commit gets a SemVer pre-release
  version, which orders it after the last release tag of its history and before
  the next one. The number of commits since that tag is the last identifier of
  the pre-release, so the versions of the commits on the main branch increase
  with every commit. The abbreviated commit hash goes into the build metadata,
  which doesn't take part in the ordering:

  | last tag          | commits since | version                       |
  |-------------------|---------------|-------------------------------|
  | `v1.15.0-alpha.1` | 27            | `1.15.0-alpha.1.27+8140f6139` |
  | `v1.14.0`         | 27            | `1.14.1-0.27+8140f6139`       |

  A release can't be followed by a pre-release of itself, because pre-releases
  order before their release. So such commits get a pre-release of the next
  patch version, whose leading numeric identifier `0` orders before any
  alphanumeric one like `alpha`. Those versions order before the next release,
  regardless of whether it's a patch, minor or major release."
  (:require
   [clojure.string :as str]))

(def ^:private describe-pattern
  "Matches the output of `git describe --tags --long` for a release tag."
  #"v(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+?))?-(\d+)-g([0-9a-f]+)")

(defn- next-patch-pre-release [major minor patch n]
  (str major "." minor "." (inc (parse-long patch)) "-0." n))

(defn from-describe
  "Returns the version of the commit `describe` is the output of
  `git describe --tags --long` for, or nil if `describe` doesn't name a release
  tag."
  [describe]
  (when-let [[_ major minor patch pre-release n hash]
             (re-matches describe-pattern describe)]
    (let [release (str/join "." [major minor patch])]
      (cond
        (= "0" n) (cond-> release pre-release (str "-" pre-release))
        pre-release (str release "-" pre-release "." n "+" hash)
        :else (str (next-patch-pre-release major minor patch n) "+" hash)))))
