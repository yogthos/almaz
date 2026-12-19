(ns almaz.ui.sidebar
  "The right-hand panel: histogram, navigator, autopilot, then three tabs:
   Enhance (denoise, sharpen), Color (the colour adjustments) and Dimensions
   (orientation and crop). Each filter has one panel, switched on and off by
   the checkbox in its header; changing a setting switches it on."
  (:require [almaz.actions :as act]
            [almaz.autopilot :as ap]
            [almaz.color :as c]
            [almaz.doc :as d]
            [almaz.engine :as eng]
            [almaz.geom :as g]
            [almaz.lens :as lens]
            [almaz.pixels :as px]
            [almaz.segment :as seg]
            [almaz.state :as s]
            [almaz.tables :as tables]
            [almaz.ui.units :refer [px]]
            [almaz.view :as v]
            [almaz.loading :as load]
            [glimmer.ratom :as r]
            [jolt.ffi :as ffi]))

(def width 340)

(defn- refs
  "The doc's stack (or the layers below `kind`) as the UI draws it."
  ([doc] (refs doc nil))
  ([doc below-kind]
   (let [ls (s/layers (:id doc))]
     (eng/layer-refs doc (if below-kind (take-while #(not= below-kind (:kind %)) ls) ls) tables/opts))))

;; ---- navigator -----------------------------------------------------------------
(defonce ^:private nav (atom {:w 300 :h 180 :ptr nil :key nil :version 0}))

(defn- nav-frame [doc rev editing?]
  (let [{:keys [w h]} @nav
        rs (when doc (refs doc))
        k [(:id doc) (:base doc) rs (select-keys doc [:orient :crop-x :crop-y :crop-w :crop-h]) editing? rev w h]]
    (when (and (:base doc) (not= k (:key @nav)))
      (let [{:keys [ptr] pw :pw ph :ph} @nav
            p (if (and ptr (= [pw ph] [w h])) ptr (do (when ptr (ffi/free ptr)) (ffi/alloc (* 4 w h))))]
        (load/render-fit! {:out p :w w :h h :bg [30 30 30 255] :doc doc :editing? editing?} (:base doc) rs)
        (swap! nav #(-> % (assoc :ptr p :pw w :ph h :key k) (update :version inc)))))
    @nav))

(defn- nav-jump! [x y]
  (when-let [doc (s/current-doc)]
    (when (:base doc)
      (let [{:keys [s ox oy]} (load/fit-geometry (:w @nav) (:h @nav) (:base doc) doc (s/editing-crop?))
            ix (/ (- x ox) s) iy (/ (- y oy) s)
            view @s/view*
            [cx cy] (v/->image view (/ (v/pane-width view) 2.0) (/ (:ch view) 2.0))]
        (swap! s/view* v/pan (* (- cx ix) (:scale view)) (* (- cy iy) (:scale view)))))))

(defonce ^:private nav-drag (atom false))

(defn navigator []
  (let [doc (s/current-doc)
        view @s/view*
        editing? (= :dimensions @s/tab*)
        {:keys [ptr w h version]} (nav-frame doc @s/pixels-rev* editing?)]
    [:canvas {:height-units 9 :events 1
              :on-configure (fn [cw ch] (swap! nav assoc :w (long cw) :h (long ch) :key nil))
              :on-press (fn [x y] (reset! nav-drag true) (nav-jump! x y))
              :on-motion (fn [x y] (when @nav-drag (nav-jump! x y)))
              :on-release (fn [_ _] (reset! nav-drag false))
              :canvas-items
              (if (and ptr (:base doc))
                (let [{:keys [s ox oy dw dh]} (load/fit-geometry w h (:base doc) doc editing?)
                      [x y rw rh] (v/visible-rect view dw dh)]
                  [{:id 1 :type :image :coords [0 0 w h] :rgba ptr :iw w :ih h :fit 0 :version version}
                   {:id 2 :type :rect :coords [(+ ox (* s x)) (+ oy (* s y))
                                               (+ ox (* s (+ x rw))) (+ oy (* s (+ y rh)))]
                    :outline [1 1 1 0.9] :width 1.5}])
                [{:id 3 :type :text :coords [(/ w 2.0) (/ h 2.0)] :anchor 0
                  :text "No image" :fill [1 1 1 0.4]}])}]))

;; ---- histogram -----------------------------------------------------------------
;; Of what the image pane shows (the full stack, adjustments included, within
;; the crop), redrawn only when that changes.
(defn- hist-cell [] (atom {:w 300 :h 100 :ptr nil :key nil :version 0}))

(defn- hist-frame
  "Draw doc's histogram (of `rs` over base, within `clip`) into `cell`."
  [cell {:keys [doc rs clip rev]}]
  (let [{:keys [w h]} @cell
        img (or (:base doc) (:preview doc))
        k [(:id doc) img rs clip rev w h]]
    (when (and img (not= k (:key @cell)))
      (let [{:keys [ptr] pw :pw ph :ph} @cell
            p (if (and ptr (= [pw ph] [w h])) ptr (do (when ptr (ffi/free ptr)) (ffi/alloc (* 4 w h))))]
        (px/draw-histogram! img rs {:out p :w w :h h :bg [30 30 30 255] :clip clip})
        (swap! cell #(-> % (assoc :ptr p :pw w :ph h :key k) (update :version inc)))))
    @cell))

(defonce ^:private hist (hist-cell))

(defn histogram []
  (let [doc (s/current-doc)
        editing? (= :dimensions @s/tab*)
        rs (when (:base doc) (refs doc))
        clip (when (and (:base doc) (not editing?)) (g/crop-rect doc))
        {:keys [ptr w h version]} (hist-frame hist {:doc doc :rs rs :clip clip :rev @s/pixels-rev*})]
    [:canvas {:height-units 4 :events 1
              :on-configure (fn [cw ch] (swap! hist assoc :w (long cw) :h (long ch) :key nil))
              :canvas-items (if (and ptr (or (:base doc) (:preview doc)))
                              [{:id 1 :type :image :coords [0 0 w h] :rgba ptr :iw w :ih h :fit 0 :version version}]
                              [])}]))

;; ---- controls ------------------------------------------------------------------
(defn- pct [x] (Math/round (* 100.0 (double x))))
(defn- index-of [xs x] (or (first (keep-indexed #(when (= x %2) %1) xs)) 0))

;; A thin gradient under a slider shows which way it moves the colour (the
;; strips share the panel width, learnt from their configure events).
(defonce ^:private strip-w (r/atom 300))
(defonce ^:private strip-cache (atom {}))
(def ^:private strip-n 96)

(defn- strip-bytes
  "RGBA8 of f(t) for t in 0..1 (f gives sRGB), cached by `key`."
  [key f]
  (or (@strip-cache key)
      (let [a (byte-array (* 4 strip-n))]
        (dotimes [i strip-n]
          (let [rgb (f (/ i (double (dec strip-n))))]
            (dotimes [ch 3] (aset a (+ (* 4 i) ch) (unchecked-byte (Math/round (* 255.0 (max 0.0 (min 1.0 (nth rgb ch))))))))
            (aset a (+ (* 4 i) 3) (unchecked-byte 255))))
        (swap! strip-cache assoc key a)
        a)))

(defn- lerp-rgb [a b t] (mapv #(+ %1 (* t (- %2 %1))) a b))

(defn- two-way
  "a at the left, grey in the middle, b at the right."
  [a b]
  (fn [t] (if (< t 0.5) (lerp-rgb a [0.5 0.5 0.5] (* 2 t)) (lerp-rgb [0.5 0.5 0.5] b (- (* 2 t) 1)))))

(defn- strip [key f]
  (let [h (px 3)
        w @strip-w]
    [:canvas {:reqheight h
              :on-configure (fn [cw _] (let [cw (long cw)] (when (and (pos? cw) (not= cw @strip-w)) (reset! strip-w cw))))
              :canvas-items [{:id 1 :type :image :coords [0 0 w h] :rgba (strip-bytes key f)
                              :iw strip-n :ih 1 :fit 0}]}]))

(defn- setting
  "A slider for colour setting `k` of `kind` (its range from almaz.color),
   in percent, with an optional gradient [key f]."
  [kind layer k label & [[skey f]]]
  (let [[_ lo hi] (get-in c/settings [kind k])]
    [:vbox {:key k :spacing 0}
     [:slider {:label label :min (* 100 lo) :max (* 100 hi) :integer 1 :value (pct (get layer k))
               :on-change #(act/set-param! kind k (/ (double %) 100.0))}]
     (when skey (strip skey f))]))

;; ---- mask ------------------------------------------------------------------------
;; A section of its filter's panel, under a rule: where the filter applies. The
;; menu starts the mask (almaz.segment: the whole image, or what a model finds);
;; the brush refines it, shown tinted over the photo while it is out.
(defn- mask-picker
  "The selection menu, and what's being found for it (always there, so the
   page doesn't change height under the pointer)."
  [lid sel finding]
  (list
   [:hbox {:key :sel :spacing 4}
    [:label {:text "Mask" :bold 1 :weight 0 :reqwidth (px 52)}]
    [:dropdown {:items seg/labels :weight 1 :value (index-of seg/keys* sel)
                :on-change #(act/select-mask! lid (nth seg/keys* (long %)))}]]
   [:label {:key :finding :text (if finding (str (seg/describe finding) "…") "")
            :text-color [1 0.85 0.4 1]}]))

(defn- brush-sliders [tool]
  [:vbox {:key :brush :spacing 4}
   [:slider {:label "Brush size" :min 4 :max 1500 :integer 1 :value (long (:radius tool))
             :on-change #(swap! s/tool* assoc :radius (double %))}]
   [:slider {:label "Hardness" :min 0 :max 100 :integer 1 :value (pct (:hardness tool))
             :on-change #(swap! s/tool* assoc :hardness (/ (double %) 100.0))}]])

(defn- mask-buttons [lid]
  [:hbox {:key :edit :align 1}
   [:button {:text "Fill" :on-click #(act/mask-fill! lid 1.0)}]
   [:button {:text "Clear" :on-click #(act/mask-fill! lid 0.0)}]
   [:button {:text "Invert" :on-click #(act/mask-invert! lid)}]])

(defn- mask-tools [layer tool]
  (let [lid (:id layer)
        active (when (= lid (:layer tool)) (:mode tool))
        req @s/mask-req*]
    (-> [:vbox {:key :mask :spacing 4}
         [:separator {:key :rule}]]
        (into (mask-picker lid (or (:mask-sel layer) :all) (when (= lid (:layer req)) (:sel req))))
        (conj [:hbox {:key :mode :spacing 4}
               [:label {:text "Brush" :weight 0 :reqwidth (px 52)}]
               [:enum {:items ["Off" "Paint" "Erase"] :weight 1
                       :value (case active :paint 1 :erase 2 0)
                       :on-change #(act/set-tool! ([:pan :paint :erase] (long %)) lid)}]]
              (when active (brush-sliders tool))
              [:slider {:key :feather :label "Feather" :min 0 :max 200 :integer 1 :value (long (:feather layer))
                        :on-change #(act/set-feather! lid (double %))}]
              (mask-buttons lid)
              (when active
                [:checkbox {:key :show :label "Show mask" :value (if (:show-mask tool) 1 0)
                            :on-change #(swap! s/tool* assoc :show-mask (pos? %))}])))))

;; ---- enhance ---------------------------------------------------------------------
(defn- layer-status [doc layer sig job]
  (cond
    (not (:enabled layer)) nil
    (nil? (:base doc)) "Waiting for the image"
    (= sig (:done-sig layer)) "Up to date"
    job (str "Processing " (or (:done job) 0) "/" (or (:total job) "…"))
    :else "Queued"))

(defn- denoise-settings [layer]
  [:slider {:label "Recover detail" :min 0 :max 100 :integer 1
            :value (pct (:detail layer))
            :on-change #(act/set-param! :denoise :detail (/ (double %) 100.0))}])

(defn- sharpen-settings [{:keys [db doc layer]}]
  (let [{:keys [model amount radius]} layer
        models [:ai :esrgan :classic]
        idx (index-of models model)]
    [:vbox {:spacing 4}
     (when (and (not= model :classic) (ap/noisy? (d/estimate doc)) (:id layer)
                (not (d/denoised-below? db (:id layer))))
       [:label {:text "Noisy image: AI sharpen amplifies noise. Turn on Denoise." :text-color [1 0.75 0.3 1]}])
     [:label {:text "Model"}]
     [:enum {:items ["AI deblur" "Real-ESRGAN" "Unsharp mask"] :value idx
             :on-change #(act/set-param! :sharpen :model (nth models (long %)))}]
     (when (= model :classic)
       [:vbox {:spacing 4}
        [:slider {:label "Radius" :min 0.5 :max 8 :precision 1 :value radius
                  :on-change #(act/set-param! :sharpen :radius (double %))}]
        [:slider {:label "Amount" :min 0 :max 300 :integer 1 :value (pct amount)
                  :on-change #(act/set-param! :sharpen :amount (/ (double %) 100.0))}]])]))

;; ---- focus -----------------------------------------------------------------------
;; Clarity (local contrast) sharpens or softens the look; Blur defocuses. With
;; a mask (Background, say) they work on just part of the photo.
(defn- focus-settings [layer]
  [:vbox {:spacing 4}
   [:slider {:key :clarity :label "Clarity" :min -100 :max 100 :integer 1 :value (pct (:focus-clarity layer))
             :on-change #(act/set-param! :focus :focus-clarity (/ (double %) 100.0))}]
   [:slider {:key :radius :label "Clarity radius" :min 1 :max 400 :integer 1 :value (long (:focus-radius layer))
             :on-change #(act/set-param! :focus :focus-radius (double %))}]
   [:slider {:key :blur :label "Blur" :min 0 :max 200 :precision 1 :value (double (:focus-blur layer))
             :on-change #(act/set-param! :focus :focus-blur (double %))}]
   [:label {:key :hint :text "Pick Background under Mask to defocus it." :text-color [1 1 1 0.55]}]])

;; ---- repair ----------------------------------------------------------------------
;; The Repair brush paints the layer's mask; the worker fills what it covers
;; from around it. Restore paints it away again.
(defn- repair-settings [layer tool]
  (let [lid (:id layer)
        active (when (and lid (= lid (:layer tool))) (:mode tool))]
    [:vbox {:spacing 4}
     [:enum {:key :mode :items ["Off" "Repair" "Restore"]
             :value (case active :paint 1 :erase 2 0)
             :on-change #(case (long %)
                           0 (act/set-tool! :pan nil)
                           1 (act/repair-tool!)
                           2 (do (act/repair-tool!)
                                 (act/set-tool! :erase (:id (d/layer-of @s/db* @s/current* :repair)))))}]
     [:slider {:key :size :label "Brush size" :min 4 :max 1500 :integer 1 :value (long (:radius tool))
               :on-change #(swap! s/tool* assoc :radius (double %))}]
     [:slider {:key :hardness :label "Hardness" :min 0 :max 100 :integer 1 :value (pct (:hardness tool))
               :on-change #(swap! s/tool* assoc :hardness (/ (double %) 100.0))}]
     [:hbox {:key :clear :align 1}
      [:button {:text "Clear repairs" :enabled (if lid 1 0) :on-click #(act/mask-fill! lid 0.0)}]]
     [:label {:key :hint :text "Paint over what to remove (R). Restore paints a repair away."
              :text-color [1 1 1 0.55]}]]))

;; ---- colour ----------------------------------------------------------------------
(defn- tone-slider [layer k label]
  [:slider {:key k :label label :min -100 :max 100 :integer 1 :value (pct (get layer k))
            :on-change #(act/set-param! :light k (/ (double %) 100.0))}])

(defn- light-settings [layer]
  [:vbox {:spacing 4}
   [:slider {:label "Exposure" :min -5 :max 5 :precision 2 :value (:exposure layer)
             :on-change #(act/set-param! :light :exposure (double %))}]
   (tone-slider layer :contrast "Contrast")
   (tone-slider layer :highlights "Highlights")
   (tone-slider layer :shadows "Shadows")
   (tone-slider layer :whites "Whites")
   (tone-slider layer :blacks "Blacks")
   (tone-slider layer :saturation "Saturation")
   [:button {:text "Auto exposure" :on-click act/auto-exposure!}]])

(def ^:private hsl-strip-base [0.8 0.3 0.25])

(defn- hsl-settings [layer]
  [:vbox {:spacing 4}
   (setting :hsl layer :hs-hue "Hue"
            [[:hsl :hue] #((c/transform :hsl {:hs-hue (- (* 2 %) 1)}) hsl-strip-base)])
   (setting :hsl layer :hs-sat "Saturation"
            [[:hsl :sat] #((c/transform :hsl {:hs-sat (- (* 2 %) 1)}) hsl-strip-base)])
   (setting :hsl layer :hs-vib "Vibrance"
            [[:hsl :vib] #((c/transform :hsl {:hs-sat (* 0.5 (- (* 2 %) 1))}) [0.6 0.5 0.45])])])

;; selective colour: a row of swatches picks the band the sliders edit
(defonce ^:private band* (r/atom :red))

(defn- band-picker [layer]
  (let [n (count c/bands)
        w @strip-w h (px 22)
        cell (/ w (double n))
        cur @band*]
    [:canvas {:reqheight h :events 1
              :on-configure (fn [cw _] (let [cw (long cw)] (when (and (pos? cw) (not= cw @strip-w)) (reset! strip-w cw))))
              :on-press (fn [x _] (reset! band* (nth c/bands (max 0 (min (dec n) (long (/ x cell)))))))
              :canvas-items
              (vec (for [[i b] (map-indexed vector c/bands)
                         :let [x0 (+ (* i cell) 2) x1 (- (* (inc i) cell) 2)
                               edited? (some #(not (zero? (double (get layer (c/sel-key b %) 0.0)))) [:hue :sat :bri])]]
                     {:id (inc i) :type :roundrect :coords [x0 3 x1 (- h 3)] :radius 4
                      :fill (conj (c/band-colours b) 1.0)
                      :outline (cond (= b cur) [1 1 1 1] edited? [1 1 1 0.45] :else [0 0 0 0.4])
                      :width (if (= b cur) 2.5 1)}))}]))

(defn- band-hue-shift [rgb t] ((c/transform :hsl {:hs-hue (* 0.25 (- (* 2 t) 1))}) rgb))

(defn- selective-settings [layer]
  (let [b @band*
        col (c/band-colours b)
        k #(c/sel-key b %)]
    [:vbox {:spacing 4}
     [band-picker layer]
     [:label {:text (str (get {:red "Reds" :orange "Oranges" :yellow "Yellows" :green "Greens" :cyan "Cyans"
                               :blue "Blues" :purple "Purples" :magenta "Magentas"} b))}]
     (setting :selective layer (k :hue) "Hue" [[:sel b :hue] #(band-hue-shift col %)])
     (setting :selective layer (k :sat) "Saturation"
              [[:sel b :sat] #((c/transform :hsl {:hs-sat (- (* 2 %) 1)}) col)])
     (setting :selective layer (k :bri) "Brightness"
              [[:sel b :bri] #(lerp-rgb (mapv (partial * 0.3) col) (lerp-rgb col [1 1 1] 0.5) %)])]))

(defonce ^:private range* (r/atom :midtones))

(defn- balance-settings [layer]
  (let [rng @range*
        k #(c/bal-key rng %)]
    [:vbox {:spacing 4}
     [:dropdown {:items ["Shadows" "Midtones" "Highlights"] :value (index-of c/ranges rng)
                 :on-change #(reset! range* (nth c/ranges (long %)))}]
     (setting :balance layer (k :cr) "Cyan / Red" [[:bal :cr] (two-way [0.2 0.75 0.75] [0.85 0.25 0.25])])
     (setting :balance layer (k :mg) "Magenta / Green" [[:bal :mg] (two-way [0.8 0.3 0.75] [0.3 0.75 0.3])])
     (setting :balance layer (k :yb) "Yellow / Blue" [[:bal :yb] (two-way [0.85 0.75 0.2] [0.3 0.5 0.9])])
     (setting :balance layer (k :sat) "Saturation" [[:bal :sat] #(lerp-rgb [0.45 0.45 0.45] [0.85 0.25 0.2] %)])
     (setting :balance layer (k :bri) "Brightness" [[:bal :bri] #(lerp-rgb [0.15 0.15 0.15] [0.85 0.85 0.85] %)])]))

;; ---- graphs (levels, curves) ----------------------------------------------------
(def ^:private channel-colours {:r [1 0.45 0.45 1] :g [0.45 1 0.5 1] :b [0.5 0.65 1 1]})

(defn- graph-frame
  "A graph's mapping between curve space (0..1) and a w x h canvas inset by pad."
  [[w h] pad]
  (let [iw (- w (* 2 pad)) ih (- h (* 2 pad))]
    {:w w :h h :pad pad
     :sx (fn [v] (+ pad (* v iw))) :sy (fn [v] (+ pad (* (- 1 v) ih)))
     :->x (fn [x] (/ (- x pad) (double iw))) :->y (fn [y] (- 1.0 (/ (- y pad) (double ih))))
     :->value (fn [x] (/ (- x pad) (double iw)))
     :hit (/ 9.0 (max 1.0 (min iw ih)))}))

(defn- histogram-shape
  "Channel `ch`'s histogram as one filled polygon, or nil: square-rooted
   counts (darktable draws levels' log-ish too, so small tones stay visible),
   scaled ignoring the clipped end bins."
  [{:keys [sx sy]} hist ch]
  (when-let [bins (when hist (get hist (case ch :r :r :g :g :b :b :l)))]
    (let [top (max 1.0 (Math/sqrt (double (apply max (subvec bins 1 255)))))]
      (vec (concat [(sx 0) (sy 0)]
                   (mapcat (fn [i] [(sx (/ (+ i 0.5) 256.0))
                                    (sy (min 1.0 (/ (Math/sqrt (double (nth bins i))) top)))])
                           (range 256))
                   [(sx 1) (sy 0)])))))

(defn- cached-histogram
  "256-bin histograms of what a graph's layer receives (the stack below it,
   within the crop), kept in `data` by what they depend on."
  [data doc rs rev]
  (let [k [(:id doc) (:base doc) rs (g/crop-rect doc) rev]]
    (when (and (:base doc) (not= k (:key @data)))
      (reset! data {:key k :hist (px/histogram (:base doc) rs (g/crop-rect doc))}))
    (:hist @data)))

(defn- dot-item [id x y]
  {:id id :type :oval :coords [(- x 5) (- y 5) (+ x 5) (+ y 5)]
   :fill [0.85 0.85 0.85 1] :outline [0 0 0 0.7] :width 1})

(defn- segment-items
  "A polyline as line items from id 100 (a line item draws only its first segment)."
  [colour pts]
  (map-indexed (fn [i [[x0 y0] [x1 y1]]]
                 {:id (+ 100 i) :type :line :coords [x0 y0 x1 y1] :fill colour :width 1.5})
               (partition 2 1 pts)))

(defn- graph-base-items
  "The graph's backdrop and its histogram (alpha `a`)."
  [{:keys [pad w h]} shape colour a]
  (cond-> [{:id 1 :type :rect :coords [pad pad (- w pad) (- h pad)] :fill [0.12 0.12 0.12 1]
            :outline [1 1 1 0.15] :width 1}]
    shape (conj {:id 2 :type :polygon :coords shape :fill (assoc colour 3 a) :width 0})))

;; levels: a curve over the histogram of what levels receives, with handles
;; for the black, grey and white points of the chosen channel
(defonce ^:private channel* (r/atom :rgb))
(defonce ^:private levels-drag (atom nil))
(def ^:private levels-pad 8)

(defn- levels-points [layer ch]
  (mapv #(double (get layer (c/lv-key ch %))) [:black :grey :white]))

(defonce ^:private levels-data (atom {:key nil :hist nil}))
(defonce ^:private levels-size (r/atom [300 150]))


(defn- levels-items [{:keys [sx sy pad h] :as frame} [b gr wt] colour shape]
  (let [pts (mapv (fn [i] (let [x (/ i 64.0)] [(sx x) (sy (c/level b gr wt x))])) (range 65))]
    (-> (graph-base-items frame shape colour 0.28)
        (into (for [i [1 2 3]]
                {:id (+ 10 i) :type :line :coords [(sx (/ i 4.0)) pad (sx (/ i 4.0)) (- h pad)]
                 :fill [1 1 1 0.1] :width 1}))
        (into (segment-items colour pts))
        (conj (dot-item 21 (sx b) (sy 0)) (dot-item 22 (sx gr) (sy 0.5)) (dot-item 23 (sx wt) (sy 1))))))

(defn- levels-handlers
  "Press grabs the nearest of the black, grey and white handles; drag moves it."
  [ch [b gr wt] {:keys [sx sy ->value]}]
  {:on-press (fn [x y]
               (let [hs [[:black (sx b) (sy 0)] [:grey (sx gr) (sy 0.5)] [:white (sx wt) (sy 1)]]
                     [which] (first (sort-by (fn [[_ hx hy]] (Math/hypot (- x hx) (- y hy))) hs))]
                 (reset! levels-drag which)
                 (act/set-level! ch which (->value x))))
   :on-motion (fn [x _] (when-let [which @levels-drag] (act/set-level! ch which (->value x))))
   :on-release (fn [_ _] (reset! levels-drag nil))})

(defn- levels-graph [doc layer]
  (let [ch @channel*
        frame (graph-frame @levels-size levels-pad)
        hist (when (:base doc) (cached-histogram levels-data doc (refs doc :levels) @s/pixels-rev*))
        bgw (levels-points layer ch)
        colour (get channel-colours ch [0.9 0.9 0.9 1])]
    [:canvas (merge {:height-units 8 :events 1
                     :on-configure (fn [cw chh] (let [v [(long cw) (long chh)]] (when (not= v @levels-size) (reset! levels-size v))))
                     :canvas-items (levels-items frame bgw colour (histogram-shape frame hist ch))}
                    (levels-handlers ch bgw frame))]))

(defn- levels-settings [doc layer tool]
  (let [ch @channel*
        [b gr wt] (levels-points layer ch)
        picking (when (= :pick (:mode tool)) (#{:black :grey :white} (:pick tool)))
        pick-button (fn [which label]
                      [:button {:key which :icon "EYEDROPPER" :text label
                                :description (str "Click the image to set the " label " point")
                                :on-click #(if (= picking which) (act/set-tool! :pan nil) (act/start-pick! which))}])]
    ;; the picking hint comes last: a child that appears mid-list can leave the
    ;; ones after it out of order
    [:vbox {:spacing 4}
     [:hbox {:key :pickers :spacing 4}
      [:dropdown {:items ["RGB" "Red" "Green" "Blue"] :value (index-of c/channels ch) :weight 1
                  :on-change #(reset! channel* (nth c/channels (long %)))}]
      (pick-button :black "Black") (pick-button :grey "Grey") (pick-button :white "White")]
     [levels-graph doc layer]
     [:slider {:key :black :label "Black" :min 0 :max 100 :precision 1 :value (* 100 b)
               :on-change #(act/set-level! ch :black (/ (double %) 100.0))}]
     [:slider {:key :grey :label "Grey" :min 0 :max 100 :precision 1 :value (* 100 gr)
               :on-change #(act/set-level! ch :grey (/ (double %) 100.0))}]
     [:slider {:key :white :label "White" :min 0 :max 100 :precision 1 :value (* 100 wt)
               :on-change #(act/set-level! ch :white (/ (double %) 100.0))}]
     (when picking [:label {:key :hint :text (str "Click the image to pick the " (name picking) " point")
                            :text-color [1 0.85 0.4 1]}])]))

;; curves: a channel's points over the histogram of what curves receives;
;; click to add a point, drag to move it, double-click to remove it
(defonce ^:private curve-ch* (r/atom :rgb))
(defonce ^:private curve-drag (atom nil))   ; {:i point index :step undo step}
(defonce ^:private curve-steps (atom 0))
(defonce ^:private curve-size (r/atom [300 220]))
(defonce ^:private curve-data (atom {:key nil :hist nil}))
(def ^:private curve-pad 8)
(def ^:private curve-labels ["Luminance" "RGB" "Red" "Green" "Blue"])


(defn- curve-points [layer ch] (c/parse-points (get layer (c/cv-key ch))))

(defn- grid-items [{:keys [sx sy pad w h]}]
  (for [i [1 2 3] [k coords] [[0 [(sx (/ i 4.0)) pad (sx (/ i 4.0)) (- h pad)]]
                              [1 [pad (sy (/ i 4.0)) (- w pad) (sy (/ i 4.0))]]]]
    {:id (+ 10 (* 2 i) k) :type :line :coords coords :fill [1 1 1 0.1] :width 1}))

(defn- curve-items
  "The graph's canvas items: frame, histogram, grid, diagonal, curve, points."
  [{:keys [sx sy] :as frame} {:keys [f pts colour shape]}]
  (let [curve (mapv (fn [i] (let [x (/ i 96.0)] [(sx x) (sy (f x))])) (range 97))]
    (-> (graph-base-items frame shape colour 0.22)
        (into (grid-items frame))
        ;; the straight line, faint, to compare against
        (conj {:id 30 :type :line :coords [(sx 0) (sy 0) (sx 1) (sy 1)] :fill [1 1 1 0.12] :width 1})
        (into (segment-items colour curve))
        (into (map-indexed (fn [i [px py]] (dot-item (+ 300 i) (sx px) (sy py))) pts)))))

(defn- curve-press
  "Grab the point near [cx cy], or add one there and grab that."
  [pts [cx cy] hit put!]
  (let [step (swap! curve-steps inc)]
    (if-let [i (c/point-near pts cx cy hit)]
      (reset! curve-drag {:i i :step step})
      (let [[pts' i] (c/add-point pts cx cy)]
        (reset! curve-drag {:i i :step step})
        (put! pts' step)))))

(defn- curve-handlers
  "Press adds or grabs a point, drag moves it, double-click removes it."
  [{:keys [doc layer ch pts]} {:keys [->x ->y hit]}]
  (let [put! (fn [pts' step] (act/set-curve! ch pts' step))
        current #(curve-points (or (d/layer-of @s/db* (:id doc) :curves) layer) ch)]
    {:on-press (fn [x y] (curve-press pts [(->x x) (->y y)] hit put!))
     :on-motion (fn [x y]
                  (when-let [{:keys [i step]} @curve-drag]
                    (let [cur (current)]
                      (when (< i (count cur))
                        (put! (c/move-point cur i (->x x) (->y y)) step)))))
     :on-release (fn [_ _] (reset! curve-drag nil))
     :on-double (fn [x y]
                  (reset! curve-drag nil)
                  (let [cur (current)]
                    (when-let [i (c/point-near cur (->x x) (->y y) hit)]
                      (put! (c/remove-point cur i) nil))))}))

(defn- curves-graph [doc layer]
  (let [ch @curve-ch*
        frame (graph-frame @curve-size curve-pad)
        pts (curve-points layer ch)
        hist (when (:base doc) (cached-histogram curve-data doc (refs doc :curves) @s/pixels-rev*))
        colour (get channel-colours ch [0.9 0.9 0.9 1])]
    [:canvas (merge {:reqheight (px 270) :events 1
                     :on-configure (fn [cw chh] (let [v [(long cw) (long chh)]] (when (not= v @curve-size) (reset! curve-size v))))
                     :canvas-items (curve-items frame {:f (c/curve-fn pts) :pts pts :colour colour
                                                       :shape (histogram-shape frame hist ch)})}
                    (curve-handlers {:doc doc :layer layer :ch ch :pts pts} frame))]))

(defn- curves-settings [doc layer tool]
  (let [ch @curve-ch*
        picking? (and (= :pick (:mode tool)) (= :curve (:pick tool)))]
    [:vbox {:spacing 4}
     [:hbox {:key :head :spacing 4}
      [:dropdown {:items curve-labels :value (index-of c/curve-channels ch) :weight 1
                  :on-change #(reset! curve-ch* (nth c/curve-channels (long %)))}]
      [:button {:icon "EYEDROPPER" :text "Pick"
                :description "Click the image to put a point at its tone on this curve"
                :on-click #(if picking? (act/set-tool! :pan nil) (act/start-pick! :curve ch))}]
      [:button {:text "Clear" :description "Straighten this channel's curve"
                :on-click #(act/set-curve! ch [[0.0 0.0] [1.0 1.0]] nil)}]]
     [curves-graph doc layer]
     [:label {:key :hint :text-color [1 1 1 0.55]
              :text (if picking? "Click the image to pick a tone"
                        "Click to add a point, drag it, double-click to remove")}]]))

(defn- vignette-settings [layer]
  [:vbox {:spacing 4}
   (setting :vignette layer :vig-exposure "Exposure" [[:vig :exp] #(lerp-rgb [0.05 0.05 0.05] [0.95 0.95 0.95] %)])
   (setting :vignette layer :vig-black "Black Point")
   (setting :vignette layer :vig-softness "Softness")])

(defn- bw-settings [layer]
  [:vbox {:spacing 4}
   (setting :bw layer :bw-red "Red" [[:bw :r] #(lerp-rgb [0.3 0.3 0.3] [0.9 0.25 0.2] %)])
   (setting :bw layer :bw-green "Green" [[:bw :g] #(lerp-rgb [0.3 0.3 0.3] [0.3 0.8 0.3] %)])
   (setting :bw layer :bw-blue "Blue" [[:bw :b] #(lerp-rgb [0.3 0.3 0.3] [0.3 0.5 0.95] %)])
   (setting :bw layer :bw-tone "Tone" [[:bw :tone] (two-way [0.45 0.55 0.7] [0.75 0.6 0.4])])
   (setting :bw layer :bw-intensity "Intensity")])

;; ---- panels ----------------------------------------------------------------------
(defn- layer-or-defaults
  "The doc's `kind` layer, or how it would start (off) when it has none."
  [db doc kind]
  (or (when doc (d/layer-of db (:id doc) kind))
      (merge (get-in d/kinds [kind :params]) {:kind kind :enabled false :opacity (d/default-opacity kind)})))

(def ^:private kind-settings
  "Each filter kind's settings body: (fn [ctx layer])."
  {:denoise (fn [_ layer] (denoise-settings layer))
   :sharpen (fn [ctx layer] (sharpen-settings (assoc ctx :layer layer)))
   :repair (fn [{:keys [tool]} layer] (repair-settings layer tool))
   :focus (fn [_ layer] (focus-settings layer))
   :light (fn [_ layer] (light-settings layer))
   :levels (fn [{:keys [doc tool]} layer] (levels-settings doc layer tool))
   :curves (fn [{:keys [doc tool]} layer] (curves-settings doc layer tool))
   :balance (fn [_ layer] (balance-settings layer))
   :hsl (fn [_ layer] (hsl-settings layer))
   :selective (fn [_ layer] (selective-settings layer))
   :bw (fn [_ layer] (bw-settings layer))
   :vignette (fn [_ layer] (vignette-settings layer))})

(defn- status-text
  "The layer's processing status (layer-status), nil when it has no row yet."
  [{:keys [db doc sigs job stale-id]} layer]
  (when-let [lid (:id layer)]
    (let [idx (d/layer-index db lid)]
      (layer-status doc layer (when idx (nth sigs idx)) (when (= lid stale-id) job)))))

(defn- panel-status
  "A processed filter's status line (live ones show their result instead)."
  [ctx layer]
  (when-not (d/live? layer)
    [:label {:key :status :text (or (status-text ctx layer) "Off")}]))

(defn- filter-panel
  [{:keys [db doc tool] :as ctx} kind open?]
  (let [layer (layer-or-defaults db doc kind)
        lid (:id layer)
        settings (or (kind-settings kind) (throw (ex-info "no settings panel" {:kind kind})))]
    [:panel {:key kind :text (get-in d/kinds [kind :label]) :collapsed (if open? 0 1)}
     [:checkbox {:header true :label "" :value (if (:enabled layer) 1 0) :enabled (if doc 1 0)
                 :on-change #(act/set-enabled! kind (pos? %))}]
     [:vbox {:spacing 4 :enabled (if doc 1 0)}
      (panel-status ctx layer)
      [:slider {:key :strength :label "Strength" :min 0 :max 100 :integer 1 :value (pct (:opacity layer))
                :on-change #(act/set-layer! kind :opacity (/ (double %) 100.0))}]
      (settings ctx layer)
      [:hbox {:key :reset :align 1}
       [:button {:text "Reset" :enabled (if lid 1 0) :on-click #(act/reset-kind! kind)}]]
      ;; a repair's mask is the repair itself (its own panel paints it)
      (when (and lid (:mask layer) (not (d/mask-input? layer))) (mask-tools layer tool))]]))

(defn- panels-ctx []
  (let [db @s/db*
        doc (s/current-doc)
        stale (when doc (d/next-stale db (:id doc)))]
    {:db db :doc doc :tool @s/tool* :job @s/job*
     :sigs (when doc (d/signatures db (:id doc)))
     :stale-id (when (and doc stale) (:id (nth (d/layers db (:id doc)) stale)))}))

(defn enhance-page []
  (let [ctx (panels-ctx)]
    [:vbox {:spacing 4 :padding 2}
     (for [k (d/kinds-in :enhance)] (filter-panel ctx k true))]))

(defn color-page []
  (let [ctx (panels-ctx)]
    [:vbox {:spacing 4 :padding 2}
     (for [k (d/kinds-in :color)] (filter-panel ctx k false))]))

;; ---- dimensions ------------------------------------------------------------------
;; Lens correction: the camera and lens detected from the metadata (lensfun's
;; database, or the corrections the raw file embeds), what to correct.
(defn- camera-text [exif camera]
  (cond (nil? exif) "No camera metadata"
        camera (str "Camera: " (lens/label camera))
        :else (str "Camera: " (:make exif) " " (:model exif) " (no profile)")))

(defn- lens-method-picker [layer ok]
  [:hbox {:key :method :spacing 4}
   [:label {:text "Profile" :weight 0 :reqwidth (px 52)}]
   [:enum {:items ["Auto" "Lensfun" "Camera"] :weight 1 :enabled ok
           :value (case (:lens-method layer) :lensfun 1 :embedded 2 0)
           :on-change #(act/set-param! :lens :lens-method ([:auto :lensfun :embedded] (long %)))}]])

(defn- lens-picker
  "The detected lens's candidates to choose from, or why there are none."
  [exif {:keys [lenses] detected :lens} layer ok]
  (let [labels (mapv lens/label lenses)]
    (cond
      (seq labels) [:dropdown {:key :lens-pick :items labels :enabled ok
                               :value (index-of labels (or (:lens-id layer) (some-> detected lens/label)))
                               :on-change #(act/set-param! :lens :lens-id (nth labels (long %)))}]
      exif [:label {:key :lens-none :text (str "Lens: " (or (:lens exif) "unknown") " (not in the database)")
                    :text-color [1 1 1 0.55]}])))

(defn- lens-status [ctx layer photo plan]
  (if (and photo (nil? plan))
    "Nothing to correct with for this photo"
    (str (case (:method plan) :embedded "Camera's own correction. " :lensfun "Lensfun profile. " "")
         (or (status-text ctx layer) ""))))

(def ^:private lens-options
  [[:lens-dist "Distortion"] [:lens-tca "Chromatic aberration"] [:lens-vig "Vignetting"] [:lens-fill "Fill the frame"]])

(defn- lens-checks [layer ok]
  (for [[k label] lens-options]
    [:checkbox {:key k :label label :value (if (get layer k) 1 0) :enabled ok
                :on-change #(act/set-param! :lens k (pos? %))}]))

(defn- lens-section [{:keys [db doc] :as ctx}]
  (let [layer (layer-or-defaults db doc :lens)
        exif (when doc (d/exif db (:id doc)))
        detection (when exif (lens/detect exif))
        photo (when (:w doc) (eng/lens-photo db doc))
        ok (if doc 1 0)]
    (-> [:vbox {:key :lens :spacing 4}
         [:hbox {:key :head :spacing 4}
          [:checkbox {:label "Lens correction" :value (if (:enabled layer) 1 0) :enabled ok
                      :on-change #(act/set-enabled! :lens (pos? %))}]]
         [:label {:key :camera :text-color [1 1 1 0.7] :text (camera-text exif (:camera detection))}]
         (when (some-> (:embedded photo) lens/sony-valid?) (lens-method-picker layer ok))
         (lens-picker exif detection layer ok)]
        (into (lens-checks layer ok))
        (conj (when (:enabled layer)
                (let [plan (when photo (eng/lens-plan db doc layer))]
                  [:label {:key :status :text-color [1 1 1 0.55] :text (lens-status ctx layer photo plan)}]))))))

(defn- orientation-buttons [ok]
  [:hbox {:spacing 4}
   [:button {:icon "LOOP_BACK" :text "Rotate left" :enabled ok :on-click #(act/rotate! -1)}]
   [:button {:icon "LOOP_FORWARDS" :text "Rotate right" :enabled ok :on-click #(act/rotate! 1)}]])

(defn- flip-buttons [ok]
  [:hbox {:spacing 4}
   [:button {:text "Flip horizontal" :enabled ok :on-click act/flip-h!}]
   [:button {:text "Flip vertical" :enabled ok :on-click act/flip-v!}]])

(defn- crop-inputs
  "The custom crop's size (px) or ratio, for the constraints that take one."
  [doc ok]
  (case (:constrain doc)
    :custom-size
    (let [[dw dh] (when (:w doc) (g/display-size doc false))
          [bw bh] (when (:w doc) (g/display-size doc true))]
      [:hbox {:spacing 4}
       [:number {:label "W" :min g/min-crop :max (or bw 100000) :integer 1 :value (or dw 0) :enabled ok
                 :on-change #(act/set-crop-size! % dh)}]
       [:number {:label "H" :min g/min-crop :max (or bh 100000) :integer 1 :value (or dh 0) :enabled ok
                 :on-change #(act/set-crop-size! dw %)}]])
    :custom-ratio
    [:hbox {:spacing 4}
     [:number {:label "W" :min 0.1 :max 100 :precision 2 :value (:ratio-w doc) :enabled ok
               :on-change #(act/set-ratio! % (:ratio-h doc))}]
     [:number {:label "H" :min 0.1 :max 100 :precision 2 :value (:ratio-h doc) :enabled ok
               :on-change #(act/set-ratio! (:ratio-w doc) %)}]]
    nil))

(defn dimensions-page []
  (let [doc (s/current-doc)
        ok (if (:base doc) 1 0)
        [dw dh] (when (:w doc) (g/display-size doc false))
        ci (or (first (keep-indexed (fn [i x] (when (= (:key x) (:constrain doc)) i)) g/constraints)) 0)]
    [:vbox {:spacing 6 :padding 4}
     [lens-section (panels-ctx)]
     [:separator]
     [:label {:text "Orientation" :bold 1}]
     (orientation-buttons ok)
     (flip-buttons ok)
     [:separator]
     [:label {:text "Crop" :bold 1}]
     [:dropdown {:items (mapv :label g/constraints) :value ci :enabled ok
                 :on-change #(act/set-constrain! (:key (nth g/constraints (long %))))}]
     (crop-inputs doc ok)
     (when dw [:label {:text (str "Result: " dw " × " dh " px")}])
     [:button {:text "Reset crop" :enabled (if (and (:base doc) (g/cropped? doc)) 1 0) :on-click act/reset-crop!}]
     [:label {:text "Drag the frame or its handles on the image." :text-color [1 1 1 0.55]}]]))

;; ---- layout ----------------------------------------------------------------------
(def ^:private tabs [:enhance :color :dimensions])

(defn autopilot-row []
  (let [doc (s/current-doc)]
    [:vbox {:spacing 4}
     [:hbox {}
      [:toggle {:label "Autopilot" :value (if @s/autopilot* 1 0)
                :on-change #(act/set-autopilot! (pos? %))}]]
     (when-let [est (d/estimate doc)]
       [:label {:text (ap/describe est)}])]))

(defn sidebar []
  [:vbox {:weight 0 :reqwidth (px width) :padding (px 8) :spacing (px 6)}
   [histogram]
   [navigator]
   [autopilot-row]
   [:tabs {:items ["Enhance" "Color" "Dimensions"] :stretch true
           :current (index-of tabs @s/tab*)
           :on-change #(act/set-tab! (nth tabs (long %)))}
    [:scroll {} [enhance-page]]
    [:scroll {} [color-page]]
    [:scroll {} [dimensions-page]]]])
