(ns eca-plugins.worker-deadlines)

(defn- parse-group [s]
  (when-let [[_ n seconds due] (re-matches #"([1-9][0-9]{0,5})x([1-9][0-9]{0,5})@([1-9][0-9]{0,5})" s)]
    (mapv #(Integer/parseInt %) [n seconds due])))

(defn- report [groups]
  ;; All jobs are ready now. In earliest-deadline order, one worker must
  ;; finish the cumulative work of every group due by each checkpoint.
  (let [due (reduce (fn [totals [n seconds deadline]]
                      (update totals deadline (fnil + 0) (* n seconds)))
                    (sorted-map) groups)
        work (reductions + (vals due))
        checkpoints (map vector (keys due) work)
        [deadline required] (first (filter (fn [[d w]] (> w d)) checkpoints))]
    (cond
      (some (fn [[_ seconds d]] (> seconds d)) groups)
      "A single job exceeds its deadline. Shorten or split that job before adding workers."

      deadline
      (str "One worker misses the " deadline "s deadline by " (- required deadline)
           "s (" required "s of work due). At least "
           (apply max (map (fn [[d w]] (quot (+ w d -1) d)) checkpoints))
           " workers are needed. This lower bound does not guarantee delivery.")

      :else
      "One worker can meet every deadline if it runs the earliest due jobs first. Check startup, retries and delivery separately.")))

(defn- check-deadlines [_ {:keys [argv]}]
  (let [groups (when (<= 1 (count argv) 64) (mapv parse-group argv))]
    (if (and groups (every? some? groups))
      (report groups)
      "Use /worker-deadlines 2x90@150 4x90@600 (count x seconds @ seconds until due). Supply 1–64 groups, with each number from 1 to 999999.")))

(def module
  {:id :eca-plugins/worker-deadlines
   :description "Check whether one worker can meet every deadline in a batch."
   :commands {"worker-deadlines"
              {:description "Check a batch ready now, e.g. /worker-deadlines 2x90@150 4x90@600."
               :handler check-deadlines}}})
