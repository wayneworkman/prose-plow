package us.theworkmans.proseplow.security

/**
 * Fixed 8,192-word (2^13) plain-ASCII lowercase English dictionary for 10-word portable
 * backup export keys ([ExportKey]).
 *
 * Selected deterministically from `us_gold.json` (`[a-z]{4,7}` entries) of the Misaki
 * US-English pronunciation lexicon (`datasets/hexgrad/misaki`, licensed under the Apache
 * License, Version 2.0; pinned by revision and SHA-256 in `models/manifest.json` and
 * credited in `app/notices/`), filtered to exclude slurs, profanity and vulgar slang and
 * deduplicated by pronunciation and US/UK spelling pairs so no two entries are homophones
 * or regional spelling variants.
 *
 * Split across 16 string literals so every constant stays well within the JVM class-file
 * 65,535-byte UTF-8 constant-pool limit. Changing any word or its position alters how an
 * existing 10-word export key decodes, so this table is frozen once backups are written.
 */
internal object ExportKeyWords {
    const val COUNT: Int = 8192
    const val BITS_PER_WORD: Int = 13

    val WORDS: List<String> by lazy {
        val out = ArrayList<String>(COUNT)
        for (block in BLOCKS) {
            var start = 0
            while (start < block.length) {
                val space = block.indexOf(' ', start)
                if (space < 0) {
                    out.add(block.substring(start))
                    break
                }
                out.add(block.substring(start, space))
                start = space + 1
            }
        }
        check(out.size == COUNT) { "Expected $COUNT export-key words, found ${out.size}" }
        out
    }

    val INDEX_BY_WORD: Map<String, Int> by lazy {
        val map = HashMap<String, Int>(COUNT * 4 / 3 + 1)
        WORDS.forEachIndexed { index, word -> map[word] = index }
        check(map.size == COUNT) { "Duplicate word in export-key dictionary" }
        map
    }

    private val BLOCKS: Array<String> = arrayOf(
        "aback abandon abide abiding ability able abled abler ablest aboard abolish abound about above abroad abrupt " +
        "absence absent absents absorb absurd abyss accent accept access acclaim accord accost account accrued accuse accused " +
        "accuser acetate acetic acetyl achieve aching acid acidic acidity acidly acquire acre acred acronym across acrylic " +
        "actable actant actin acting action active actor actorly actress actual actuary acuity acute acutely adamant adapt " +
        "added addend adder addled address adept adeptly adhere adjourn adjunct adjust admin admire admirer admit adopt " +
        "adopter adore adorer adoring adrenal adult advance advent adverse advert advice advise advised aerial aerobic aerosol " +
        "affable affably affects affiant affine affined affirm affixed afford afloat afore afraid after afters again against " +
        "agar aged ageless agency agenda agent aggress agile agilely agility agree agreed agrees agric ahead aide " +
        "aimless airbag airbase airbed airboat aircrew airdrop airfare airflow airfoil airglow airily airing airless airlift airline " +
        "airlock airmail airman airplay airport airship airside airtime airway aisle aisled akin alarm alarmed alas albeit " +
        "album alert alertly algae algal algebra alias alien align alike alive alkali alkalis allege alleged allele " +
        "alley allied allies allium allot allow alloy alloyed alloys allude allure ally allying almond almost aloe " +
        "alone along aloud alpha alpine already alright also alter altered alum alumni always amateur amazed amazing " +
        "amber ambient amen amend amender amends amid amidst amino ammonia amnesty among amongst amount ample ampler " +
        "amplest amplify amply amulet amuse amused amusing amyl analogy analyst anchor ancient andiron anew anger angle " +
        "angled angler angling angrier angrily angry angular animal animate anime anis ankle ankling annals annoy annoyed " +
        "annoyer annual annular anode anomaly another ante antenna anthem anti antic antics antigen antique antis antler " +
        "antral anybody anymore anyone anytime anyway anyways anywise apart apex apexes apiece apology apostle apparel appeal " +
        "appear appease append applaud applet applied applier apply appoint appose appress approve aptly aptness aquatic aqueous " +
        "arcade arcaded arcane arced arch archaic arched arches archive archly archway arcing ardent area arena argue " +
        "argued arguer argues arguing argus arid aridly arise arisen armada armed armful armless armlet armload armrest " +
        "arms army aroma arose around arrange array arrival arrive arrow artful article artisan artist artless artwork " +
        "ascend ascent ashore aside askance asker asleep aspect asphalt aspire assay assayer assert asset assign assist " +
        "assize assort assume assumed assure assured assurer aster athlete atoll atom atomic atop attach attain attempt " +
        "attend attest attic attire attorn attract attrit attune auction audial audible audibly audile audio audit audited " +
        "auditor augment aunt aura aurar aureus auth author auto autumn avail avatar aver average averred avert " +
        "avian avid avidly avocado avoid avoider await awake awaken award awarder aware away awed awesome awhile " +
        "awkward awoke axial axially axiom axis axle back backer backing backlog backup bacon badge badger badly " +
        "badness bagful baggage bagger bagging bagless bail bailer bailout bait bake baked bakery baking balance balata " +
        "balcony bald balding baldly balk ball ballade ballast baller ballet balloon ballot bamboo banana band bandage " +
        "bandbox banded bandier banding bank banker banking banner banning banns banquet banter barely bargain barite barium " +
        "barking barley barman barn barong barony barrage barred barrel barren barrier barring barter barware basal basalt",
        "base basely baseman bases basic basify basil basilar basin basis bask basket basses bast baster batch " +
        "bated bath bather baths bathtub bats batt batted batter battery batting beach beached beacon bead beaded " +
        "beading beak beaked beaker beam bean bear beard bearded bearer bearing beast beat beatbox beater beaut " +
        "beauty became because become bedded bedder bedding bedight bedrock bedroll bedroom bedside bedtime beef been beer " +
        "beetle before began begged begging begin begird begone begun behalf behave behaved behest behind behold being " +
        "belated belie belief believe belike bell belled belong beloved below belt belted belter belting bench bencher " +
        "bend beneath benefic benefit benign benison bent benzene berried beside besides best bestest bestrew beta betake " +
        "betaken betide betimes betoken betony betook betted better betting between beware beyond bias biased biasing bibbed " +
        "bibber bibbing bicycle bidder bidding bigger biggest bigly bigness bigram bikable bike biker bill billing billion " +
        "binary bind binder binding binned binning biochar biofilm biology biomass biome biotech bird birder birding birth " +
        "bishop bison bite biter biting bitted bitten bitter bittern bitts bitwise black blackly blade bladed blame " +
        "blamed bland blandly blank blanket blankly blatant blaze blazer bleach bleak bleakly blend blender bless blessed " +
        "blink blinker bliss blob block blocked blocker blog blogger blond bloom bloomer blossom blot blotted blotter " +
        "blue blued bluefin blueing bluer blues bluest bluff bluffer bluffly bluish blunt bluntly blur blurred blurry " +
        "blush blusher board boarded boast boaster boat boater boatful boating bodied body boil boiled boiler boiling " +
        "bold boldly bolster bolt bolting bond bonded bonding bone boned bonier boniest bonsai bonus bony book " +
        "bookend booking bookish booklet bookman boom boomer booming boon boost booster boot booted booth boots border " +
        "bore boredly boredom borer born bornite borough borrow boss both bother bottle bottled bottler bought bounce " +
        "bouncer bound bounder bout bower bowl bowler bowlful bowling bowls bows boxed boxful boxier boxing boxout " +
        "boyhood boyish brace bracer bracing bracket brain brained braking bran branch brand branded brander brave bravely " +
        "bravery breach bread breaded breadth break breaker breakup breath breathe breeze brew brewer brewery brewing brick " +
        "bride bridge brief briefer briefly brig brigade bright brill brim brimful brimmed brine bring bringer brink " +
        "brisk briskly brittle broach broad broaden broader broadly broast brogan broider bronze bronzed bronzer broom broth " +
        "brother brought brow brown browse browser brunch brunt brush brushed brut bubble bubbler bubbly buck bucket " +
        "buckle buckler budded budding buddy budget budwood buff buffer buffet buffets bugged bugging buggy build builder " +
        "buildup built bulb bulk bulker bulkier bulkily bulky bull bullish bullpen bumble bump bumper bunch bund " +
        "bundle bundler bung bunk bunker bunny buoy burble burden bureau bureaus burg burger burlier burly burnt " +
        "burst burster bury buses bushed bushel bushing busier busiest busily busking busload busman busway busy butane " +
        "button buyer buying buyout buzz buzzed buzzer buzzing byes bypass cabbage cabbed cabbing caber cabin cabinet " +
        "cable cacao cacti cactus cadmium cafe cage caged cake calash calces calcium calends calf calico call " +
        "caller calling calmer calmest calmly caloric calorie calque calves came camel cameo camera camp camper campily " +
        "camping campion campus canal canard cancel candid candied candle candler candy cane caned caner canine canned",
        "canner canning cannot canoe canon canopy cant canvas canyon capable capably cape caped caper capful capias " +
        "capital caplet capote capped capper capping caps capsule captain caption capture caramel caravan carb carbide carbon " +
        "card carder cardio cardoon care career careful carful cargo carinal caring carline carload carman carmine carnet " +
        "carouse carp carper carpet carping carport carrel carried carrier carrot carry cart cartful cartoon carve carved " +
        "carven carver carving cascade case cased caseous cash casing casino cast caster casting castle castled castoff " +
        "casual catch catcher catchy cater caterer catfish cathead cathode cation catlike catted catting cattle caucus caught " +
        "causal cause causer caution cavalry cave caveat caver cavern caving cease cedar ceiling celery cell celled " +
        "cellist cement census cent centaur centime central centric century ceramic cere certain certify chain chair chalk " +
        "chamber champ chance change changer channel chant chanter chap chapel chapped chaps chapter char charade charge " +
        "charged charger charier charily charism charity charm charmed charmer charred chart charter chase chassis chat chatbot " +
        "chatted chatter cheap cheaply checked cheek cheeked cheer cheerly cheers cheery cheese cheesy cheetah chef chemist " +
        "cherish cherry chess chest chew chewer chewier chewy chic chick chicken chicly chid chief chiefly child " +
        "chill chilled chiller chimney chin chinned chip chipped chipper chipset choice choir choose chooser chop chopped " +
        "chopper chops chore chorus chose chosen chrome chromed chuck chuckle chunk chur churn cider cinema circa " +
        "circle circlet circuit circus citable citied citizen citrus city civic civics civil civilly clad clade claim " +
        "claimer clam clammed clamp clan clarify clarity clash clasher clasp class classic classy clause claw clawed " +
        "clay clean cleaner cleanly cleanse cleanup clear clearer clearly cleated cleave cleome clerk clerkly clever clevis " +
        "click client cliff climate climb climber clinch cling clinger clip clipped clipper cloak clock clocker clog " +
        "clogged clogger clone close closed closely closer closers closes closet closing closish closure clot cloth clothed " +
        "clothes cloths clotted cloud cloudy clout clover clown club clubbed clubber clubman clue clued clueful clueing " +
        "clues clump clumsy cluster clutch clutter coach coal coaler coaling coast coastal coaster coat coated coating " +
        "coax coaxer coaxing cobalt cocoa coconut code codec coded coder coding coexist coffee coffer cogged cohort " +
        "coil coin coiner coir cold coldish coldly collage collar collate collect college collet collide collier colloid " +
        "collude column colure comb combed comber combine combo combust come comedic comedy comely comer comet cometh " +
        "comfort comic comical coming comital comity comm comma command commend comment commit common commons commove commute " +
        "comp compact compand company compare compass compel comper compete compile comping complex comply compony comport compose " +
        "compost compote compute concave conceal concede concept concern concert conches concise concoct concuss condign condone conduct " +
        "conduit condyle cone coned confect confer confide confine confirm conform confuse confute conger congest conical conics " +
        "connect conoid conquer consent consign consist console consort consult consume contact contain contend content contest context " +
        "contort contour control conure convert convex convey convoke cook cooked cooker cookery cookie cooking cookout cooktop " +
        "cool coolant cooled cooler cooling coolish coolly coop cooper cope coped coper copier coping copious copped " +
        "copper copping copter copy copyist coral cord corded cording core corer corium corn cornea corneal corned",
        "corner cornet corpus corral correct cortex cosine cosmic cosmos cost costard costate costive costly costume cottage " +
        "cotton couch could counsel count counter country county coup couple coupled coupler coupon coups courage courant " +
        "courier course courser court courtly cousin cove coved cover covert coverts coveted coving cowboy cower coyly " +
        "coyness coyote crab crabbed cradle craft cram crammed crammer cramped crane crank cranked crash crate crater " +
        "crave craver craving craw crawl crawler crawly cray cream creamed creamer creamy creance crease creased create " +
        "creator cred credit creed creek crept crest crested crew crewed crib cribbed cribber crick cricked cricket " +
        "crier crimper crimson crisp crisper crisply crispy crit critic critter croc crop cropped cropper crore cross " +
        "crossly crow crowd crowded crowed crown cruces crucial cruise cruiser crumb crumbed crumble crumbly crunch crunchy " +
        "crush crushed crusher crust crusted cryptic crypto crystal cubbed cubbing cube cubic cues cuff cuffed cuisine " +
        "cull culled culler culling culture cumin cunning cupful cuplike cupped cupping curable curacy curate curated curates " +
        "curator curd cure curer curfew curious curium curl curler curlier curling curly current curried currier curry " +
        "cursor curtail curtain curule curve curved cushion custody custom customs cutback cutdown cute cutely cuticle cutlet " +
        "cutline cutoff cutout cutover cutter cutting cutwork cyan cyber cycle cyclic cycling cyclist cyclone dabbed dabber " +
        "dabbing daily dairy dais damask dammar damp damper damping damply damsel damson dance dancer dancing dare " +
        "darer daring dark darker darkly darling dart darter darts dash dashed dasher dashing data datable dataset " +
        "date dated dater dawn dawning daybed daybook daylily daylong daypack daysail dayside daytime daywear daywork deal " +
        "dealer dealign dealing dealt dearest dearly debar debark debate debater debeak debit debited deboard deboss debrief " +
        "debris debug debut debye decad decade decagon decal decamp decan decanal decane decant decency decent decide " +
        "decided decider decile decimal deck decked decking declaim declare declaw decline decode decoder decor decoy decree " +
        "decreed decrees decry decrypt dedans deduce deduct deed deem deep deepen deeper deeply deer default defend " +
        "defer defier define defined definer deflect defocus defog deforce defray defrost deft deftly defy degas deglaze " +
        "degree degust dehorn delate delator delay delayer dele deled delete delight delimit delink delish delist deliver " +
        "delta deluge delve delver demand demerit demo demos demote demount demure denary denier denim denned denning " +
        "denote dense densely density dent dental dentist deny depart depend depict deplane deploy depose deposit depot " +
        "depth depute deputes deputy dequeue derail derate derisk derive derm desalt descant descend descent deseed desert " +
        "deserts deserve design desilt desist desk deskill desktop desman despite destain destine destiny detach detag detail " +
        "detect detent deter detour detract detrain detune devalue develop device devise devoice devoid devote devoted dewater " +
        "diagram dial dialect dialed dialer diamond diary dice diced dicer dictate diction diesel diet dietary dieted " +
        "dieter dieting diff differ diffuse digest digests digger digging digit digital dignity digraph digress digs dilemma " +
        "dilute diluted diluter dime dimer dimly dimmed dimmer dimmest dimming dimness diner ding dinger dining dinned " +
        "dinner dinning diode dioxide diploma dipole dipped dipper dipping dire direct direful direly dirt disband discard " +
        "discern disco discuss dish dished dishful dismiss dispel display disport dispose dispute disrate dissect distaff distant",
        "distend distich ditch dive diver divers diverse divert divest divide divided divider divier divine diviner diving " +
        "divisor docent docile dock docker doctor dodge dodger does dogdom dogged dogger doglike dogwood doing doll " +
        "dollar dolphin domain dome domed domical doming domino donair donate donator done donkey donned donner donning " +
        "donor door doorway dorm dormant dormer dorsal dosage dose dossier doter doting dotted dotter dotting double " +
        "doubler doubt doubter dough dove doves down downer downier downily dozen drag dragger drain drainer dram " +
        "drama dramedy drank drastic draw drawer drawing drawler drawn dream dreamed dreamer dress dressed dresser drew " +
        "dried dries driest drift drifter drill driller drink drinker drip dripped drive driven driver driving droid " +
        "drone drop dropped dropper drove drover drum drummed drummer drums dryer dryly dryness drywall dual dually " +
        "dubbed dubbing duck ducker ducks duct ducting dueler duly dunk dunning dura durable during dusk dusking " +
        "dust duster dustier dustily dusty dutiful duty dwell dwelled dweller dyeable dyed dyeing dynamic dynasty each " +
        "eagerly eagle earache eared earful earless earlier early earmark earn earner earnest earring earth earthly earthy " +
        "ease easeful easer easier easiest easily east eastern easting easy eatable eaten eater eaves echo echoer " +
        "echoing eclipse ecology economy edge edged edger edging edible edit edited editing edition editor educate eerie " +
        "eerily effable efface effect effort effuse eggless egoless eight eighth eighty either eject elastic elbow elder " +
        "elderly eldest elect elector electro elegant element elevate eleven elicit elite elks ellipse else elusive elves " +
        "email embank embargo embark embassy embed emblem embody emboss embower embrace emerald emerg emerge eminent emit " +
        "emitted emitter emoji emotion emotive empath empathy emperor empire employ empower emptier emptily empty emulate enable " +
        "enabled enabler enact enamel encage encamp encase enchant enclave encode encoder encore encrypt endear endian ending " +
        "endive endless endmost endorse endower endplay ends endued endues enduing endure enduro endways energy enforce engage " +
        "engaged engine engraft engram engross engulf enhance enjoy enjoyer enlarge enlist enough enrich ensign ensile ensued " +
        "ensues ensuing ensure entail entails entases enter enteral entice entire entitle entity entrain entreat entropy entry " +
        "envelop envoy enzyme epic episode epoch epoxy equable equably equal equaled equally equant equate equator equine " +
        "equip equites equity erase erased eraser erosion erratic erring error escape escaped escaper escrow essay essayed " +
        "essays essence estate esteem ester estival estreat estuary etched etching eternal ethane ethanol ether ethic ethical " +
        "ethics ethos evade evader evasion even evening evenly event eventer ever every evident evoke evoker evolve " +
        "exact exactly exalted exam examine example exceed excel except excerpt excess excite excited exciter exclaim exclude " +
        "excuse excused excuses exec exempt exert exhibit exist exit exited exiting exotic expand expect expel expend " +
        "expense expert expire explain explant explode explore export expose exposed exposer expound express extant extend extent " +
        "extra extract extreme eyebrow eyed eyeful eyeing eyeless eyelet eyelid eyewear fabless fabric facade face faced " +
        "facer facet faceted facial facies facile facing fact faction factive factoid factor factory factual facture facula " +
        "facular faculty fade fader fail faint faintly fair fairing fairish fairly fairway fairy faith fake faker " +
        "fall fallen faller falling fame famed family famous fancier fancily fancy fandom fanned fanner fanning fantasy",
        "fard farina farm farmed farmer farming farrow fascia fashion fast faster fastest fate father faucet fauna " +
        "faunas faux favicon feast feaster feather feature federal feed feeder feeing feel feeler feeling fees feet " +
        "feline fell feller fellies felloes fellow felt felted fence fencer fencing fend fender ferment fern ferns " +
        "ferret fertile festive fetch fetcher fetter fewer fibber fibbing fibrous fiction fiddly field fielder fierce fierier " +
        "fierily fiery fifteen fifth fifthly fifty figged figging figment figural figure filbert file filer fileted filial " +
        "filing fill filler fillet filling filly film filmdom filmier filmily fils filter final finale finally finance " +
        "finback find finding fine finely finery finest finger finial finical fining finish finite finless finned finning " +
        "fire firebox firelit fireman firepit firer firing firm firmly first fiscal fish fisher fishery fishes fishing " +
        "fitful fitly fitment fitness fitted fitter fittest fitting five fiver fives fixable fixate fixed fixedly fixer " +
        "fixing fixity fixture flag flagged flagger flame flank flanker flap flapped flapper flare flared flash flask " +
        "flat flatly flatted flatten flatter flax flea fled fleece fleet fleetly flew flews flex flexed flick " +
        "flicker flies flight flip flipped flipper float floater flock flood floor floppy flora floral floss flour " +
        "flow flowing flown fluency fluent fluff fluffy fluid fluidly flung flurry flush flushed flusher flux flyable " +
        "flyer flying flyness foam foaming focal focus focuser focuses fodder fogged fogging foil folate fold folder " +
        "folding foliage folk follow fond font food foot footage footbed footed footer footing footman footway forage " +
        "forager foray forb force forcer forcing forearm foreign foreleg foreman foresee forest foretop forever forge forged " +
        "forger forget forgive forgot fork forked forkful form formal formant format formate former formula fort fortis " +
        "fortune forty forum forums forward fossil foster found founder four fourth fragile frail frailly frame framed " +
        "framer framing frank franked franker frankly fray frayed free freed freedom freeing freely freer freest freeway " +
        "freeze freezer freight fresh fresher freshly fret fretful fretted friable fridge fried friend fringe fringed frivol " +
        "frog frogged from front frontal fronted frontes frost frosted froward froze frozen fruit fruited fruiter fryer " +
        "fuel fueled fueling full fuller fulling fully functor fund funder funding fungal fungi fungus funicle funk " +
        "funkier funkily funky funnel funnier funnily funny funster furless furnace furnish furred furrier furry further fused " +
        "fusion future fuzz fuzzed fuzzier fuzzily fuzzy gadded gadding gadget gaily gain gainer gainful gaiter galaxy " +
        "gall gallery galling gallon game gamely gamer gaming gamma gammer gaper gaping gapped gapping garage garden " +
        "garlic garment garner garnish gaseous gases gasify gasket gasman gassed gasser gate gateway gather gave gaze " +
        "gazer gear gearbox gearing gecko geese gelatin gemlike gemmed gene genera general generic genetic genial genies " +
        "genius genome genomic genre gens gent gentes gentle gentler gently genuine genus geology gesture getter ghee " +
        "giant gift gifted gigged gigging giggly gimmick ginger ginner giraffe girl gist give given giver giving " +
        "glacial glacier glad gladder gladly glam glammed glance glare glaring glass glasses glaze glazed glazer glazing " +
        "glean gleaner glide glider gliding glim glimmer glimpse glitch glitter glob global globe glory gloss glosser " +
        "glossy glove gloved glow glower glowing glucose glue glued glueing glues gluten glycol glyph goal goalie",
        "goat goes going gold golden golf golfer golfing gone good goodbye goodish goodly goods goose gorge " +
        "gotten gourmet govern gown grab grabbed grabber grace grad gradate grade grader gradine gradual graft grafter " +
        "grain grained grainer gram grammar gran grand grandly grandma granite grant granted granter graph graphic grapple " +
        "grasp grasper grass grassy grated grating gravel gravity graze grazer grazing grease great greater greatly green " +
        "greenly greet greeter grep grew grid gridded gridder grill griller grin grind grinder grinned grinner grip " +
        "gripped gripper grit grits gritted gritty grizzly grocer grocery groom groove grooved ground group grouper grouse " +
        "grout grouter grow grower growing growler growly grown growth guard guarded guess guesser guest guide guided " +
        "guild guilder guise guitar gull gummed gumming gust gutter gypsum habit habitat hadada hadron hail hailer " +
        "hair haircut haired hairier hairily hairnet hairy half halfway hall hallway halogen halt halter halting halves " +
        "hammed hammer hamster hand handbag handcar handful handier handily handle handled handler handoff handout handsaw handset " +
        "handy hangar happen happier happily happing happy hard harden harder hardier hardily hardish hardly hardman hardtop " +
        "hardy harmony harness harrow harvest hash hashed hashtag hast haste hastily hatable hatch hath hatted hatter " +
        "hauler have haven haver hawk hawker haze hazel hazer hazing head headed headend header headful headier " +
        "headily heading headman headset headway heal healer healing health healthy heap heaped heaping heard hearer hearing " +
        "heart hearted hearty heat heated heater heating heaven heavier heavily heavy hedge hedger heed heedful heeled " +
        "heftier heftily hefty height heir held helical helium helix helm helmed helmer helmet help helper helpful " +
        "helping hemmed hemming hence herald herb herbal herbed herder here hereby herein heritor hermit hero heroic " +
        "heroine heroism herring hers herself hexagon hiatus hidden hide hider hiding high higher highest highly highway " +
        "hike hiker hiking hilar hilltop himself hind hinder hinge hinged hinging hint hipness hipped hipper hippest " +
        "hired hirer hiring hist histone history hitch hitcher hither hitless hitter hitting hive hives hoard hobby " +
        "hockey hold holdall holder holding holdout holiday hollow holster homage home homely homier homily homing hominy " +
        "homolog hone honed honest honesty honey honeyed hoof hoofed hoofer hoofs hook hooked hooking hoop hooped " +
        "hooper hope hopeful hoper hopped hopper hopping horary horizon horn horned horse horsey hose host hostler " +
        "hotel hotline hotlist hotly hotness hotter hottest hotword hour hourly house housed houses housing hover hoverer " +
        "however howler howling hued hueless huge hugely huger hugest hugged hugger hugging hull hulled human humane " +
        "humanly humble humbler humeral humid humidly humify hummed humming hundred hung hunt hurdle hurdler hurried hurry " +
        "husband hushed hutlike hutment hutted hutting hybrid hydro hype hyper iceberg icebox iced icier iciest icily " +
        "iciness icing icon iconic idea ideal ideally ideate ident idle idler idlest igneous ignite igniter ignore " +
        "ignorer illite illude illume image imager imagery imagine imaging imagism imagist imago immense immerse immune impact " +
        "impanel impark impart impend impetus implant implied implore imply import imports impose impost impound impress imprest " +
        "imprint improv improve impulse impute inapt inaptly inarch inboard inborn inbound inbox inbuilt incant incense incent " +
        "inch incise incite inciter incline include incog income incur incurve incuse indeed indene indent indents index",
        "indexer indexes indices indie indite indium indole indoor indoors indraft indrawn indris induce inducer induct indulge " +
        "indult indwell inert inertia inertly inexact infall infancy infauna infeed infer infield infill infills infirm infix " +
        "infixed inflame inflect inflow influx info infold inform infract infuse infuser ingest ingoing ingot ingrain ingrown " +
        "inhabit inhale inhaler inhere inherit inhibit inion initial inject inker inking inlaid inland inlay inlayer inlet " +
        "inmost innate inner innerly inning innings input inquire inquiry inroad inrush inseam insect insert inserts inset " +
        "inshore inside insider insight insist insofar insole inspan inspect inspire instant instar instate instead instep insula " +
        "insular insured insurer intact intake integer intend intense intent inter interim intern intimal into intone intro " +
        "intron intrust invent inverse invert inverts invest invite invited inviter invites invoice invoke invoker involve inward " +
        "inwards iodine iron ironer ironic ironing irony island isolate isotope issue issued issuer issues issuing item " +
        "itself ivied ivoried ivory jacket jade jammed jammer jamming jarful jargon jarred jawed jazz jazzer jeans " +
        "jellied jelly jetted jetting jewel jewelry jigsaw jobber jobbing jogged jogger jogging join joiner joinery joke " +
        "joking journal journey joyful judder judge jugful juice juiced juicer juicier juicily juicy jump jumper jumpier " +
        "jumpily jungle jungled junior jury just justice justify justly kale kayak kayaker keen keener keening keenly " +
        "keep keeper keeping kelp kennel kept keratin kernel ketchup kettle keyed keyer keyless keynote keys keyway " +
        "keyword kickoff kidded kidder kidding killick kiln kinase kind kindler kindly kindred kinetic king kingdom kingly " +
        "kinless kiss kitchen kite kiting kitten kitty knee kneeing knees knew knit knitted knitter knock knocker " +
        "knot knots knotted knotter know knower knowing known label labeler lace lacing lack lacking lactic lactose " +
        "ladder ladies lading lady lagged lagger lagging lagoon laid lake lakebed lakelet laker lamb lambda lamber " +
        "lambing lammed lamp land landed lander landing landman lane lanner lantern lapful lapped lapping lapse lapsed " +
        "laptop large largely larger largest largish larva larvae larval lasagna laser lash lashed last lasting latch " +
        "late lately latency latent later lateral latest latex latexes latices latish lats latter lattice laud lauded " +
        "lauds laugh laugher launch laundry lava laver lavish lawful lawman lawn lawned lawyer laxly laxness layback " +
        "layer layered layman layoff layout layover lead leaded leader leading leaf leafed leafier leafy league leagued " +
        "leaguer leagues leak leakage leaked leaker leakier leaking leaky lean leaned leaning leanly leap leaped leaper " +
        "leapt learn learned learner learnt lease leash least leather leave leaved leaver leaves lecture ledge ledger " +
        "left leftish legacy legal legally legate legator legend legged legger legging legible legibly legion legit legman " +
        "legroom legume legwork leisure lemma lemmas lemming lemon lend lender lending length lengthy lens lensed lent " +
        "leopard leptin less lessen lesser lesson lest letter letting lettuce level levelly lever levied levy liaison " +
        "liberal liberty library lichen lidded lidless lieu life lifer lift lifter ligand light lighted lighter lightly " +
        "lights likable likably like likely liking lilac lily limb limbed limber lime limed limier limina liminal " +
        "limit limited limiter limner line lineage linear lined lineman linen liner lineup ling linger lining link " +
        "linkage linker linking links lint linter lion lipid lipless lipped lipping liquid list listbox listed listen",
        "lister listing literal lith lithium litter little livable live lively liver lives living lizard load loaded " +
        "loader loading loaf loafer loan loaner lobbed lobbing lobby lobe lobed lobster local locale locally locate " +
        "locator loci lock locked locker lockout locular locule locus locust lodge lodged lodger lodging loft lofted " +
        "lofter loftier loftily lofty logbook logged logger logging logic logical login logion logo logoff logout logwood " +
        "long longer longest longing longish look looker looking lookout lookup looming loop looper loose loosely loosen " +
        "lore lotion lottery loud loudly lounge lounger lovable love lovely loving lower lowest lowland lowlier lowlily " +
        "lowly lowness loyal loyally loyalty lucid lucidly luck luckier luckily lucky luggage lugged lugger lugging lull " +
        "lumber lunar lunch luncher lush lushly lute luxury lyric machine macro macular made mage magian magic " +
        "magical maglev magma magnet magret maid maiden mail mailbox mailed mailer mailing main mainly maintop majesty " +
        "major majorly make maker makeup making maleate mall malling malt malted mammal mammoth mana manage manager " +
        "mandate maned manes manful manga mango maniple mankind manned manner mansion mantle manual many maple mapless " +
        "mapped mapper mapping marble marbled marcher marg margin marine mark marked marker market marking markup marline " +
        "marly marquee married marrow marry marsh mart marvel mascot mash mashed mask masked masker mason masonry " +
        "mass massage massive mast masted match matched matchup mate mater math maths matier matily matinal matoke " +
        "matrix matron matte matted matter matting mature maxim maximal maximum maybe mayest maying mayor mayoral maze " +
        "mazer meadow meal mean meaning meanly means meant measure mech medal medaled media medial median mediant " +
        "medic medical medium mediums medley meet meeting meetly mega megs melody melon melt melted melter melting " +
        "member meme memo memoir memory mend mender mending menial mention mentor menu menus merch mercury mere " +
        "merely merge merger merino merit merited merrier merrily mesh meshed message meta metage metal metaled metamer " +
        "metate meteor metered methane method methyl metic metical metope metric metro mice micro midair midday middle " +
        "midiron midline midmost midrib midriff midship midsize midsole midst midterm midtown midway midweek might mighty migrate " +
        "milady mild mildew mildly mile mileage miler milium milk milker mill milled millet milling million milord " +
        "mimer mimic minced mind minded minder mindful mindset mine mineral mini minim minimal minimum mining minion " +
        "minis miniver minnow minor minster mint minted minter minus minute miracle mirror misdate miskey misname misplay " +
        "misread miss missing mission missish missive mist mistier mistily mistime mistook mistral mistype mite mitosis mixable " +
        "mixed mixer mixture mobile modal modally mode model modem modern modest modesty modify modish modular module " +
        "modulo modulus moist moistly molar molding mole moll molten moment monarch money moneyed moneyer monies moniker " +
        "monism monist monitor monkey mono monody monsoon month monthly mood moon mooneye moonlet moonlit moonset moose " +
        "moot moral morale morally more mores morion morning morph morsel mortar mosaic moss mossed most mostest " +
        "mostly motel moth mother motif motile motion motive motley motor motto mound mount mounted mounter mouse " +
        "mouser movable movably movant move mover movie moving mower mowing much muchly mugful mulch multure mummed " +
        "mummer mumming mural murine murrey muscle muscled muse museum mush musher music musical musing muss must",
        "mustard muster mustier mustily mutable mutate mutator mutter mutton mutual mutule myriad myself mystery nail nailed " +
        "nailer name namely nand nano napped napping narrow nascent nation natural nature natured naval navy near " +
        "nearby nearer nearest nearly neat neatly neck necked necker necking nectar need needful needier needle needler " +
        "needs neigh neither neon nephew nerve nerved nest nested nester nestful nesting netball netbook netful netted " +
        "netter netting network neural neuron neutral neutron never newborn newer newest newish newly newness news newsman " +
        "next nexus nexuses nibs nice nicely niche nick nickel nicker niece niftier niftily nifty night nightly " +
        "nine ninety ninth ninthly niter nitrate noble nobler noblest nodded nodding node noise nominal nominee nonage " +
        "nonagon nonane nonart nonary nonbank noncore nondrip none nones nonism nonjury nonpast nonplus nonslip nonstop nonsuit " +
        "nonuse nonword nonzero noon norite norm normal north norther nose nosed nosing notable notably notary notate " +
        "notch notched notcher note noted notice notify notion noun nourish novel novelty novice nowcast nowed nowhere " +
        "nowise nozzle nuance nuanced nuclei nucleic nucleus null numeral numeric numina nurse nursery nursing nurture nutlike " +
        "nylon oaktag oasis oatcake oater oatmeal object objects oblique observe obtain obvious occupy occur ocean oceanic " +
        "octane octopus oddment oddness offer offerer office officer offing offline offload offset offsets offside often oftener " +
        "oiled oiler oilier oilless oilman older oldest oldness oldster olive omega omit omitted once oneness oner " +
        "oneself ongoing onion onliest online onliner only onset onstage onto onward opacity opaque open opener opening " +
        "openly opera operand operant operate operose opinion optic optical optics optimal optimum option orange orbit orbital " +
        "orbited orbiter orchard orchid order orderer orderly ordinal oregano organ organic origami origin osmosis other otter " +
        "ought ounce ours ourself outact outage outback outbid outbox outcall outcome outcrop outdoor outdraw outearn outer " +
        "outfall outfit outflow outfly outgain outgas outgoes outgrow outhaul outing outland outlast outlay outlet outlier outline " +
        "outlive outlook outmost outpace outplay outpoll outport outpost output outran outrank outride outrode outrun outrush outsell " +
        "outset outside outsize outsold outsole outstay outstep outtake outturn outward outwash outwear outwit outwork oval oven " +
        "over overall overarm overate overawe overbid overdub overdye overfly overlap overlay overly overran overrun oversaw oversee " +
        "overset oversew overt overtip overtly overtop owing owner oxide oxygen oyster ozone pace pacer pack package " +
        "packed packer packet packing packman padded padding paddle paddler page pageant pager paid paint painted painter " +
        "pair paired pairing palace pale palely palette paling pall palled palling pally palm palmed palmful palp " +
        "panache panada panda pane panel panful panicle panned panning pant panting pantry paper paperer paprika para " +
        "parable parade parader paradox paragon paraph parcel parched pard parent parer parings parison parity park parkade " +
        "parkier parking parklet parkour parley parpen parr parring parrot parsing parsley part partake parter partial partier " +
        "parting partite partly partner partook partway party parvis pass passade passage passant passer passing past pasta " +
        "paste pastel pastime pasting pastry pasture patch patcher patency patent pater path pathing paths pathway patina " +
        "patio patly patness patrol patron patted patter pattern patting pause pave paved paver paving payable payback " +
        "payday paydown payer payload payment payoff payout payroll peach peak peaked pean peanut pearl pearled pearler",
        "pearly peat pedal pedaled pedaler peel peeler peer pellet pencil pendant pending penguin penman penned pennies " +
        "penning penny pension pent penult people pepper peptide percent percept perch perches perf perfect perform perfume " +
        "perhaps period perique perk perm permit permits perpend perron persist person persona persons pert pertain pertly " +
        "peruke peruse petaled petrel petted petter petting phase phased phaser phasing phon phone phonics phot photino " +
        "photo photon phrase physic physics piano pianos pick picker pickle pickled pickler pickoff pickup picnic picture " +
        "piece piecer pied pierced pigeon pigment pile piling pillar pillow pilot piloted pinch pinched pine pinesap " +
        "pinetum ping pinger pink pinked pinkly pinned pinning pint pioneer pipe pipeful piping pipless pipped pipping " +
        "piston pitch pitcher pitting pivot pivotal pivoted pixel pizza place placer plaid plainly plan planar plane " +
        "planet planish plank planked planned planner plant planter planula plaque plasma plaster plastic plat plate plateau " +
        "plater plating platoon platter play playact player playful playlet playoff plaza pleach please pleased pleated pledge " +
        "pledger plenty pliable pliers plot plotted plotter plug plugged plugger plum plumage plumber plumed plural plus " +
        "plush plushly plywood pocket podcast podium podiums poem poet poetic poetics poetry point pointed pointer poised " +
        "poke poker polar polish polite politer polity poll pollard polled pollen pollex polo poly polygon polymer " +
        "pomp pond ponder pony pool popcorn poplin popover popped popper poppied popping popply poppy popular porch " +
        "porous port portal portend portent portico portion portlet portly portray posada pose poser posit posited poss " +
        "post postage postal postbox postdoc poster postern postfix posting postman posture potable potage potash potato potent " +
        "potful potion potted pottery potting pouch pouched poultry pound pounder pour pourer powder powdery power prairie " +
        "praise preamp prebend prebook precast precent precept precess precise precook predate predawn predial predict preempt prefab " +
        "preface prefect prefer prefill prefix preform pregame prelife prelim preload premier premise premium premix prep prepack " +
        "prepaid prepare prepay prepend preplan prepose prepped prepreg presage presale present preset preside presort press pressed " +
        "presser presume pretax pretend pretty prevail prevent preview prewire price pricey pride prim primacy primal primary " +
        "prime primer priming primly primula print printer prior priory prism privacy private prized probate probe probity " +
        "problem proceed process proctor procure prod prodded prodder produce product profile profit profuse prog project proline " +
        "prolong prom promise promo promote prompt prone pronoun proof proofed prop propane propel propene proper propose " +
        "propped props prose proser prosper protect protein protist protium proton proud proudly prove proved proven proverb " +
        "provide proving provost prow prowess proxy prudent public publish puck pucker pudding puff puffed puffer pull " +
        "puller pulley pullout pulp pulper puls pulse pulser pump pumped pumper pumpkin punnet punster punt pupil " +
        "puppet puppy pure puree purees purely purify purine purism purist purlin purple purply purport purpose purr " +
        "purse purser pursue pursued pursuer pursues pursuit purvey purview push pushful putback putout putted putter putting " +
        "puzzle puzzled puzzler pyramid quad quaint quake qualify quality quant quantum quarry quart quarter quartz query " +
        "quest quester queue queued queuing quick quicker quickly quiet quieter quietly quilt quilted quilter quinoa quint " +
        "quite quiz quizzed quizzer quizzes quota quote rack racket rackets radar radial radian radiant radices radicle",
        "radii radio radish radium radius radome radula radular raft rafter rafting rail railer railing railway rain " +
        "rainbow rainfly rainier rainy raise raised rake raker rallier rally rammer ramming ramp ranch rancher random " +
        "rang range rank ranker ranking rankly rapid rapidly rapport raptly rare rarebit rarely rarer rarest raring " +
        "rarity ratable ratably rate rather ratify rating ratio ration ratite ratoon rattly rawly razor reach reacher " +
        "react reactor read readapt reader readier readily reading readmit readopt readout reads ready reagent real realign " +
        "realism realist reality really realm reap reapply rear rearer rearm reason rebadge rebaked rebar rebase rebate " +
        "rebid rebids rebind reblog rebook reboot reboots rebore rebored rebores rebound rebrand rebuff rebuild rebuilt rebury " +
        "rebus rebuses rebut recall recalls recap recaps recast receipt receive recency recent recess recipe recital recite " +
        "reciter reck reckon reclaim reclose recode recon record records recount recoup recover recross recruit recur recurve " +
        "recycle redder reddest reddish redeem redial redid redly redness redoes redoing redone redos redoubt redound redout " +
        "redox redraft redraw redrawn redrew reduce reducer redwood reef reel reeler reeve reface refer referee refill " +
        "refills refine refined refiner refit refits reflag reflect reflet reflex reflow reflux refocus reforge reform refract " +
        "refrain reframe refresh refuel refund refunds refurb regain regal regale regally regard regency regent regex regift " +
        "regild region reglaze reglet regorge regrade regroup regrow regular rehash rehear reheard reheat reheats reheel rehire " +
        "rehome rehouse reissue rejoice rejoin rekey relabel relate related relater relax relaxed relaxer relay relayed relays " +
        "relearn release relent relet reliant relic relief relieve relight reline relink relish relit relive reload relook " +
        "relume rely remade remain remains remake remakes remap remark remarry rematch remedy remind remiss remits remix " +
        "remixed remixer remixes remnant remodel remold remote remoter remount removal remove removed remover rename renew renewal " +
        "renewed renewer renown rent rental rented renter rents reoccur reopen reorder repack repaid repaint repair repaper " +
        "repass repast repay repeal repeat repine repique replace replan replant replay replays replica replier reply repo " +
        "repoint report repose repost repress reprice reprint repro reprove reptile repute request require requite reran rerate " +
        "reread rereads reroof reroute rerun resale resat rescale reseal reseed resell resend reserve reset reshape reshore " +
        "reshow reside residue resile resin resit resits resize resold resolve resort resound respect respell respire respite " +
        "respond respray rest restage restart restate restful restock restore restudy restyle result resume retable retag retail " +
        "retain retake retaken retakes retell retest retests rethink reticle retie retold retook retool retort retrace retrain " +
        "retread retro retrod retry retted retting retune return retype reunion reunite reuse reused reuses reusing revalue " +
        "revamp reveal revel revenue reverb revers reverse revert reverts revet review revise revised reviser revisit revival " +
        "revive reviver revved revving reward rewash rewatch reweigh rewind rewinds rewire reword rework rewrap rewrite rewrote " +
        "rezone rhino rhombus rhythm ribbing ribbon ribless rice ricer rich richer riches richly ridding ride rider " +
        "ridge ridged riding rife riff rift rigger rigging right righter rightly rigid rigidly rimless rind ring " +
        "ringed ringer ringing rink rinse ripe ripely ripen ripped ripper ripping ripple ripply rise risen riser " +
        "rising rive rived river rivered road roadbed roadmap roadway roam roamer roaming roar roarer roaring roast",
        "roasted roaster robe robot robotic robust rock rocker rockery rocket rockier rockily rocking rocky rodless rodlike " +
        "role roller rollick rolling rollout rolly roof roofer roofing roofs rooftop rook room roomed roomer roomful " +
        "roomier roomily roost rooster root rooter rope roper roping rose roseate rosebud roster rotate rotor round " +
        "rounded rounder roundly roundup routine rover rower rowing royal royally royalty rugby rugged rule ruled ruler " +
        "ruling runback rundown rune runged runlet runner runnier running runny runoff runout runtime runway rural rurally " +
        "rush rushed rusher rushing rust rustic rustier rustily rusting rusty sack sackful sacking sadder saddest saddle " +
        "saddler safe safely safer safest safety saga sage sagely sagged sagger sagging said sailed sailing sailor " +
        "salable salad salade salary sale salient saline sallet salmon salon salsa salt saltbox salted salter saltern " +
        "saltier salting salty salute saluter salvage salver same sample sampler sand sandbag sandbar sandbox sander sandfly " +
        "sandier sanding sandlot sandpit sandy sane sanely sang sans sapless sapped sapper sapping satang satcom satiety " +
        "satiny satisfy sauce sauced saucer savable save saver saving savvy sawlike sayable sayer saying says scalar " +
        "scale scaled scaling scan scanned scanner scarf scarfed scarfs scenery scenic scented schema schemas scheme schemer " +
        "scholar school science scoop scooper scoot scooter scope score scorer scout scouter screen scrim script scroll " +
        "scuba sculpt seabag seabed seabird seafood seagull seakale seal sealant sealer sealift sealing seamark seamed seamer " +
        "seaport search seared searing seaside season seat seated seating seaward seaway seaweed secant second section sector " +
        "secure sedan seed seeded seeing seek seeker seem seeming seemly seen seep segment seismic seldom select " +
        "self selfing seller selves semi seminar semis senary send sender sending senior sensate sense sensor sensory " +
        "sequel sequent serene serger serial series serine serious serous serrate serried serve server servery service serving " +
        "servlet servo sesame session setose sett setter setting settle settler settlor setup seven seventh seventy several " +
        "sewed sewing shad shade shading shadow shake shaker shale shall shallow shalt shampoo shape shaped shapely " +
        "shaper share shared sharer shark sharp sharpen sharper sharply shave shaver shaving shearer shears sheave sheaves " +
        "shed shedder sheep sheer sheet sheeted shelf shelter shelves shied shield shift shifter shimmer shine shined " +
        "shiner shinier shinily shining shiny ship shiplap shipped shipper shipway shirt shirted shod shoe shoeing shoes " +
        "shop shopped shopper shore shoring short shorten shorter shortly should shovel show showed shower showier showily " +
        "showing showman shown shrimp shrimps shrub shrug shrunk shuffle shunt shunter shutoff shutout shuttle shyer shyest " +
        "shyly shyness sibling side sidearm sidebar sidecar sided siding sieve sighted sighter sightly sigma sign signage " +
        "signal signer signify signing signory silage silane silence silent silica silicon silk silken silkier silkily silky " +
        "sill silt silting silver silvern silvery similar simile simmer simoom simul simurg since sincere sing singed " +
        "singer singing single singlet singly sink sinker sipped sipper sipping sister site siting sitter sitting sixer " +
        "sixteen sixth sixthly sixty sizable size sized sizer skate skater skates skating sketch skiable skid skied " +
        "skier skiing skill skilled skillet skim skimmed skimmer skip skipped skipper skis skyer skyless skyline skyward " +
        "slab slabbed slabber slate sled sledded sleep sleeper sleepy sleety sleeve sleeved sleigh slender slept sleuth",
        "slice sliced slicer slick slicker slickly slid slide slider sliding slight slim slimmed slimmer sling slip " +
        "slipped slipper slogan slope sloped sloping slot slotted slow slower slowest slowish slowly slyer slyest slyly " +
        "slyness small smaller smart smarter smartly smile smiler smiling smooth snack snail snap snapped snapper snippet " +
        "snow snowcap snowcat snowily snowy soak soaker soaking soap soapier soapily soapy soar soarer soaring soberer " +
        "soberly socage soccer social society sock socket socking soda sodium sofa sofar soft soften softish softly " +
        "soil solace solar sold solder sole solely soles solid solidly solo soluble solute solve solvent solver " +
        "some someday somehow someone somite sonar sonata song sonic sonics sonnet soon soonish soot soothe soother " +
        "sort sorted sorter sortes sorties sought soulful sound sounder soundly soup source south sower sown sows " +
        "soybean space span spanned spanner spar spare sparely sparer sparing spark sparkly sparred sparrow spatial spawn " +
        "spawner speak speaker spec special species specify speckly specs spect spectra sped speech speed speeded speeder " +
        "speedy spell speller spend spender spent sphere spill spiller spin spinach spindle spinner spiral splake splash " +
        "splice spline splint split splosh spoke spoken sponge sponger sponsor spool spoon spooner sport sporter spot " +
        "spotted spotter sprang spray sprayer spread spring sprint sprite sprout spruce sprung spun spur spurred squall " +
        "squally square squared squarer squark squash squeal squid squids squill squint squire squirl squish stable stabler " +
        "stack stacked stacker stadium staff staffed staffer stage staid stair stake stall stamina stamp stamper stance " +
        "stand standby stander staple stapled stapler star starch stardom starer starlit starred starrer start starter stat " +
        "statant state stated stately stater static statice statics station statism stats statue statued stature status statute " +
        "staunch stay stayer stead steady steam steamed steamer steel steep steeply steerer stellar stem stemmed step " +
        "stepney stepped stepper stere stereo stern sterned sternly stick sticker still stimuli stir stirred stirrer stitch " +
        "stock stocked stocker stoical stoked stone stood stop stoping stopped stopper storage store storer storm stout " +
        "stoutly stove stoved strand strata strath straw streak stream street stretch striata striate stride strider string " +
        "stripe striven stroll strong strung student studied studio stuff stuffed stuffer style styler styling stylish subacid " +
        "subbed subbing subduct subedit subform subject subjoin sublate sublet sublime submenu submit subplot subsea subset subsoil " +
        "subsong subtend subtext subtle subtler subtly subtype subunit suburb subvent subway subweb subzero succeed success such " +
        "sucrose sued suer sues suffice suffix suffuse sugar sugared sugary suggest suit suited suiting sulfate sulfide " +
        "summary summed summer summing summit summon summons sump sunbeam sunbelt sunbird sundew sundial sundown sundry sunfast " +
        "sunfish sung sunk sunlamp sunless sunlike sunlit sunned sunnier sunnily sunning sunny sunrise sunroof sunroom sunset " +
        "sunspot sunstar sunsuit suntan sunward super superb supped supper supping supply support suppose supra surd sure " +
        "surely surf surface surfer surfing surge surname surpass surplus surreal survey surveys sushi suspend suspire sustain " +
        "swap swapped swapper swarm swarmer swath swather swathes swaths sway swaying sweep sweeper sweet sweeter sweetly " +
        "swell swelled swept swift swiftly swim swimmer swing swirl switch swoop swung symbol synergy syntax synth " +
        "syrup system tabbed tabbing table tablet tacit tacitly tack tacker taco tactile tagger tagging tailor takable",
        "take taken takeoff takeout taker taking tale talent talk talker talking tall tally tamable tandem tang " +
        "tangent tangly tangy tanned tanning tape taper tapped tapper tapping tarp tarring task taste taster tastier " +
        "tastily tasting tasty taught tautly taxa taxi taxied taxiing taxis teach teacher team tech techno tedded " +
        "tedder tedding teed teeing tell teller telling temp tempo tempos tenable tenace tenancy tend tender tenner " +
        "tennis tens tensile tensor tent tented tenter tenth tenthly tenure tenured term terra terrain terret test " +
        "testate tetra tetrad text textile texting textual texture than thanage thank thanks that thaw thawing thee " +
        "theine their theirs them theme themed then thence theorem theory thereby therein thereof thereto therm thermal " +
        "these theses thesis theta they thick thickly thin thing think thinker thinly thinned thinner third thirdly " +
        "thirty this those thou though thought thread three thresh thrill thrive thrived through throw thrown thumb " +
        "thumbed thunder thus thusly tick ticker ticket ticking tidal tidally tide tidier tidiest tidily tidy tieless " +
        "tier tiered tiger tile tiler tiling till tiller tilt tilter timber time timed timely timeous timer " +
        "times timing tined ting tinging tingly tinier tiniest tinily tink tinkly tinned tinner tinning tint tinted " +
        "tinter tiny tipped tipper tipping title titled toast toasted toaster today toed toeing toeless tofu toggle " +
        "token told toll tomato tone toned toner tong tongs tonight took tool toolbar toolbox tooler tooling " +
        "toolkit toolset tooltip topic topical topmost topness topped topper topping topsoil torch tore torn torque torrent " +
        "toss total totaled totally totem toter totted totter totting tour tourer tourism tourist tourney towable toward " +
        "towel tower towered town townish townlet toylike trace tracer tracing track tracker tract tractor trade traffic " +
        "trail trailer train trained trainer trait tram transit travel tray trayful tread treaded treader treat treater " +
        "treaty treble tree treed treeing trees treetop trek trekked trekker trend trendy triable triage tribute trickle " +
        "tried triene trig trigged trigon trilogy trim trimer trimly trimmed trimmer trio triode triose trip triple " +
        "triply tripod tripos tripped trireme triumph triune trivia trodden trope trophy trough trouper trouser trout trove " +
        "trover truck trucker true trued truer trues truest truing truly trumpet trunk trunks truss trusser trust " +
        "trusted trustee truster truth truths trying tryout tubbing tube tuber tubful tubing tubs tubular tugged tugger " +
        "tugging tuition tumble tumbled tumbler tuna tunable tunas tundra tune tuneful tuner tuning tunnel turbine turbo " +
        "turf turn turned turnery turning turnkey turnoff turnout turtle tutor twelve twenty twice twin twiner twinned " +
        "twist twister twofer twoness tying type typical typify typing typist ultra unalike unban unbar unbelt unbend " +
        "unbent unbind unblock unbolt unbound unbox unboxed unbrace unbuild unbuilt unbury uncage uncap uncase unchain unclamp " +
        "unclasp unclick uncloak unclog unclose uncoil uncover uncrate uncross uncrown uncurl undated under undergo undid undine " +
        "undo undock undoes undoing unduly undyed undying unearth unease uneaten unfelt unfix unfixed unfocus unfold unfroze " +
        "unfused unglued ungreen ungroup unhand unhandy unhitch unhook unicorn unified uniform union unique unison unit unitary " +
        "unite unity unknit unknot unlace unlaid unlash unlatch unlay unlearn unless unlike unlined unlink unlit unload " +
        "unlock unloop unloose unmade unmake unmask unmet unmixed unnoted unpack unpair unpaved unpeg unpick unpin unplug",
        "unquote unravel unread unreel unrig unrip unroll unroof unroot unrope unsaid unsay unseal unseat unsee unsend " +
        "unset unsharp unshed unship unsized unsling unsnap unsold unsown unspent unspool unstep unstick unstop unsung unswept " +
        "untack untag untaken untamed unteach unthaw untick untidy untie untied until untimed unto untold untried untruss " +
        "untuck untwist untying unusual unveil unwind unwired unwoven unwrap unzip upbeat upbuild upcast upcoast upcode upcycle " +
        "update updated updates updraft upend upfield upflung upfront upgrade upheld uphill uphold upkeep uplift uplight uplink " +
        "uplist upload uploads upmost upon upper upping upraise upright uprise upriver uproot uprose uprush upscale upsell " +
        "upshift upside upsize upskill upslope upstage upstart upstate upsurge upsweep upswell upswept upswing uptake uptempo upthrow " +
        "uptick uptime uptown uptrend upturn upward upwind urban usable usage used useful user uses usher using " +
        "usual usually utility utmost vacuum valance valence valency valiant valid validly valine valise valley value valued " +
        "values valuing valve valved vanilla vantage variant varied variety various varnish varying vase vaseful vast vastly " +
        "vault vaulted vaulter vector veggie vehicle veil veiled veiling velvet vend vendor vent vented venter venture " +
        "venue verb verbal verbing verge verger veriest verify verily verism verity versant verse versed versify versine " +
        "version versus vert vertex very vessel vest vested vesting viable vibrant victory victual vide video view " +
        "viewer viewing village vine vining vintage vinyl viol violet violin violist violone virtual visa visage visher " +
        "visible visibly vision visit visited visitor visored visual vital vitally vitamin vivid vividly vocal vocally voice " +
        "voiced voicer volant volary volley volt voltage volume volute votary votive voucher vowel voweled voyage vying " +
        "wafer wage wager waist waisted waiter waiting waiver wake waked wakeful waker waking walk walkout walkway " +
        "wall wallaby walled wallet walleye walnut wand wander want warble ward warder warier wariest warily warm " +
        "warmer warmly warmth warn warp warper wash washer washing watch watcher water waterer watery wats watt " +
        "wattage wave wavelet waves waving waxer waxing wayside wayward wealth wealthy wear wearer wearing weave weaving " +
        "webbed webbing webcam webcast webinar webmail website webwork wedding wedge week weekday weekend weekly weigh weigher " +
        "weight welcome weld welder well were west western westing wetland wetly wetted wetting whale whales what " +
        "whatnot wheat wheel when whence where whereas whereat whereby wherein whether which while whiles whilst whir " +
        "whisk whisker whisper whist whistle whit whoever whole wholly whom whooper whoosh whose whys wide widely " +
        "widen widener wideout wider widest widget width wield wielder wigged wigging wiggly will willed willing willow " +
        "wind windage winder windier windily winding window windrow winds windy wine wing winger winglet wink winker " +
        "winner winning winnow winter wire wired wirer wiring wisdom wise wisely wiser wisest wish wisher wishful " +
        "with withes withies within without witness wittier wittily witting witty wizard wonder wont wonted wooded wooden " +
        "woodier woodman woody wool word wordage wordier wordily wording wore work workbox workday worked worker working " +
        "workman workout worktop world worldly worth worthy would woven wrap wrapped wrapper wrench wrist wrister written " +
        "wrote yacht yard yardage yardarm yarn year yearly yearner yeast yellow yield yielder yoga yogurt yolk " +
        "young younger your yours youth youths zebra zero zinc zipped zipper zipping zone zoned zoning zoom",
    )
}
