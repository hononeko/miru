<script lang="ts" module>
	export type PatternIconKey =
		| 'trophy'
		| 'clapperboard'
		| 'users'
		| 'building'
		| 'flame'
		| 'film'
		| 'zap'
		| 'tv'
		| 'monitor'
		| 'compass'
		| 'trending_up'
		| 'calendar'
		| 'check_circle'
		| 'moon'
		| 'clock'
		| 'hard_drive'
		| 'tree_pine'
		| 'heart'
		| 'sprout'
		| 'sun'
		| 'leaf'
		| 'snowflake'
		| 'sparkles';

	export const KIND_ICON_MAP: Readonly<Record<string, PatternIconKey>> = {
		all_time_milestone: 'trophy',
		record_year: 'trophy',
		director_obsession: 'clapperboard',
		frequent_face: 'users',
		studio_affinity: 'building',
		timely_festive_studio: 'building',
		longest_streak: 'flame',
		evergreen_recent_streak: 'flame',
		dry_spell_comeback: 'flame',
		timely_festive_dec_binge: 'flame',
		movie_marathon: 'film',
		movieMarathon: 'film',
		timely_winter_marathon: 'film',
		timely_new_year_marathon: 'film',
		timely_winter_long_night_epics: 'film',
		multi_sitting_epic: 'film',
		signature_genre: 'film',
		season_speedrun: 'zap',
		instant_watch: 'zap',
		instantWatch: 'zap',
		cinema_4k_ratio: 'tv',
		device_loyalty: 'monitor',
		device_screen_hopper: 'monitor',
		away_from_home: 'compass',
		timely_summer_on_the_road: 'compass',
		timely_festive_away_from_home: 'compass',
		discovery_rate: 'compass',
		new_release_explorer: 'compass',
		evergreen_mood_phase: 'trending_up',
		evergreen_watch_pace: 'trending_up',
		evergreen_genre_shift: 'trending_up',
		genre_shift: 'trending_up',
		yoy_pace: 'trending_up',
		timely_season_delta: 'trending_up',
		timely_festive_december_lift: 'trending_up',
		seasonal_format_shift: 'trending_up',
		annual_ritual: 'calendar',
		busiest_single_day: 'calendar',
		timely_halloween_ritual: 'calendar',
		timely_festive_ritual: 'calendar',
		timely_new_year_ritual: 'calendar',
		timely_valentines_ritual: 'calendar',
		timely_season_ritual: 'calendar',
		timely_halloween_week_peak: 'calendar',
		year_bookends: 'calendar',
		peak_season: 'calendar',
		movie_completion_rate: 'check_circle',
		season_finisher: 'check_circle',
		night_owl: 'moon',
		nightOwl: 'moon',
		timely_summer_night_shift: 'moon',
		timely_halloween_midnight: 'moon',
		occasion_nye_midnight: 'moon',
		halloween_week_binge: 'moon',
		occasion_halloween_week: 'moon',
		timely_festive_cozy_week: 'tree_pine',
		holiday_cozy_week: 'tree_pine',
		occasion_holiday_cozy_week: 'tree_pine',
		valentines_day: 'heart',
		occasion_valentines_double_feature: 'heart',
		clockwork_slot: 'clock',
		longest_unbroken: 'clock',
		longestUnbroken: 'clock',
		dust_collector: 'clock',
		long_time_no_see: 'clock',
		multi_year_slow_burn: 'clock',
		widest_time_jump: 'clock',
		favorite_decade: 'clock',
		favoriteDecade: 'clock',
		data_streamed: 'hard_drive'
	};
</script>

<script lang="ts">
	import Building from '@lucide/svelte/icons/building';
	import Calendar from '@lucide/svelte/icons/calendar';
	import CircleCheck from '@lucide/svelte/icons/circle-check';
	import Clapperboard from '@lucide/svelte/icons/clapperboard';
	import Clock from '@lucide/svelte/icons/clock';
	import Compass from '@lucide/svelte/icons/compass';
	import Film from '@lucide/svelte/icons/film';
	import Flame from '@lucide/svelte/icons/flame';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Heart from '@lucide/svelte/icons/heart';
	import Leaf from '@lucide/svelte/icons/leaf';
	import Monitor from '@lucide/svelte/icons/monitor';
	import Moon from '@lucide/svelte/icons/moon';
	import Snowflake from '@lucide/svelte/icons/snowflake';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Sprout from '@lucide/svelte/icons/sprout';
	import Sun from '@lucide/svelte/icons/sun';
	import TreePine from '@lucide/svelte/icons/tree-pine';
	import TrendingUp from '@lucide/svelte/icons/trending-up';
	import Trophy from '@lucide/svelte/icons/trophy';
	import Tv from '@lucide/svelte/icons/tv';
	import Users from '@lucide/svelte/icons/users';
	import Zap from '@lucide/svelte/icons/zap';
	import type { WrappedPatternTheme } from '$api/types';

	const THEME_ICON_MAP: Readonly<Record<WrappedPatternTheme, PatternIconKey>> = {
		festive: 'tree_pine',
		halloween: 'moon',
		valentines: 'heart',
		new_year: 'sparkles',
		spring: 'sprout',
		summer: 'sun',
		autumn: 'leaf',
		winter: 'snowflake'
	};

	type Props = {
		kind?: string | null;
		theme?: WrappedPatternTheme | null;
		class?: string;
	};

	let { kind = null, theme = null, class: className = 'h-3.5 w-3.5' }: Props = $props();

	const iconKey = $derived.by<PatternIconKey>(() => {
		const normalizedKind = kind?.trim();
		if (normalizedKind && KIND_ICON_MAP[normalizedKind]) {
			return KIND_ICON_MAP[normalizedKind];
		}
		if (theme && THEME_ICON_MAP[theme]) {
			return THEME_ICON_MAP[theme];
		}
		return 'sparkles';
	});
</script>

{#if iconKey === 'trophy'}
	<Trophy class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'clapperboard'}
	<Clapperboard class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'users'}
	<Users class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'building'}
	<Building class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'flame'}
	<Flame class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'film'}
	<Film class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'zap'}
	<Zap class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'tv'}
	<Tv class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'monitor'}
	<Monitor class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'compass'}
	<Compass class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'trending_up'}
	<TrendingUp class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'calendar'}
	<Calendar class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'check_circle'}
	<CircleCheck class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'moon'}
	<Moon class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'clock'}
	<Clock class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'hard_drive'}
	<HardDrive class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'tree_pine'}
	<TreePine class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'heart'}
	<Heart class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'sprout'}
	<Sprout class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'sun'}
	<Sun class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'leaf'}
	<Leaf class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else if iconKey === 'snowflake'}
	<Snowflake class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{:else}
	<Sparkles class={className} aria-hidden="true" data-pattern-icon={iconKey} />
{/if}
