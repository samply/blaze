(ns blaze.build.version-test
  (:require
   [blaze.build.version :as version]
   [blaze.build.version-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest from-describe-test
  (testing "tagged commit"
    (testing "release"
      (is (= "1.14.0" (version/from-describe "v1.14.0-0-g3a5f1c2d0"))))

    (testing "pre-release"
      (is (= "1.15.0-alpha.2" (version/from-describe "v1.15.0-alpha.2-0-g0ee643240")))))

  (testing "commit after a pre-release"
    (testing "appends the number of commits to the pre-release"
      (is (= "1.15.0-alpha.1.27+8140f6139"
             (version/from-describe "v1.15.0-alpha.1-27-g8140f6139"))))

    (testing "pre-release containing hyphens"
      (is (= "1.15.0-rc-1.3+8140f6139"
             (version/from-describe "v1.15.0-rc-1-3-g8140f6139")))))

  (testing "commit after a release is a pre-release of the next patch version"
    (is (= "1.14.1-0.27+8140f6139"
           (version/from-describe "v1.14.0-27-g8140f6139"))))

  (testing "unknown output"
    (is (nil? (version/from-describe "8140f6139")))
    (is (nil? (version/from-describe "foo-1-g8140f6139")))))
