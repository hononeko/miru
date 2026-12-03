<script lang="ts">
	import { Popover } from 'bits-ui';
	import Calendar from '@lucide/svelte/icons/calendar';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import type { DateFormatPreference } from '$api/types';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { cn, dateFormatPlaceholder, formatCalendarDate, parseCalendarDateInput } from '$lib/utils';

	type Props = {
		/** Selected calendar date in `YYYY-MM-DD` format, or `''` when unset. */
		value: string;
		onchange?: (value: string) => void;
		/** Optional upper bound in `YYYY-MM-DD` format; dates after `max` are disabled in the calendar. */
		max?: string;
		/** Optional lower bound in `YYYY-MM-DD` format; dates before `min` are disabled in the calendar. */
		min?: string;
		/** Reference "today" date in `YYYY-MM-DD` format (defaults to browser local today). */
		today?: string;
		/** Display and manual-entry date format; defaults to the user's preference. */
		dateFormat?: DateFormatPreference;
		id?: string;
		ariaLabel?: string;
		placeholder?: string;
		busy?: boolean;
		disabled?: boolean;
		/** Stretch to fill container width (default false for compact inline filter bars). */
		fullWidth?: boolean;
		/** Render as a compact calendar icon trigger button (useful for mobile toolbars). */
		compact?: boolean;
		onopen?: () => void;
		class?: string;
	};

	const WEEKDAYS = ['Su', 'Mo', 'Tu', 'We', 'Th', 'Fr', 'Sa'] as const;
	const WEEKDAY_LONG = ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'] as const;
	const MONTHS: ReadonlyArray<SelectOption<string>> = [
		{ value: '0', label: 'January' },
		{ value: '1', label: 'February' },
		{ value: '2', label: 'March' },
		{ value: '3', label: 'April' },
		{ value: '4', label: 'May' },
		{ value: '5', label: 'June' },
		{ value: '6', label: 'July' },
		{ value: '7', label: 'August' },
		{ value: '8', label: 'September' },
		{ value: '9', label: 'October' },
		{ value: '10', label: 'November' },
		{ value: '11', label: 'December' }
	];

	function localTodayIso(): string {
		const now = new Date();
		return formatIso(now.getFullYear(), now.getMonth(), now.getDate());
	}

	function formatIso(year: number, monthIndex: number, day: number): string {
		return `${String(year).padStart(4, '0')}-${String(monthIndex + 1).padStart(2, '0')}-${String(day).padStart(2, '0')}`;
	}

	function parseIsoParts(iso: string): { year: number; month: number; day: number } | null {
		const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(iso.trim());
		if (!m) return null;
		const year = Number(m[1]);
		const month = Number(m[2]) - 1;
		const day = Number(m[3]);
		const check = new Date(year, month, day);
		if (check.getFullYear() !== year || check.getMonth() !== month || check.getDate() !== day) {
			return null;
		}
		return { year, month, day };
	}

	let {
		value = $bindable(''),
		onchange,
		max,
		min,
		today,
		dateFormat,
		id,
		ariaLabel = 'Select date',
		placeholder,
		busy = false,
		disabled = false,
		fullWidth = false,
		compact = false,
		onopen,
		class: className = ''
	}: Props = $props();

	let open = $state(false);
	let inputEl: HTMLInputElement | undefined = $state();
	let draftText = $state('');

	const resolvedDateFormat = $derived<DateFormatPreference>(
		dateFormat ?? preferencesStore.prefs.dateFormat
	);
	const resolvedPlaceholder = $derived(placeholder ?? dateFormatPlaceholder(resolvedDateFormat));
	const resolvedToday = $derived(today || localTodayIso());
	const todayParts = $derived(parseIsoParts(resolvedToday) ?? { year: new Date().getFullYear(), month: new Date().getMonth(), day: new Date().getDate() });

	let viewYear = $state(new Date().getFullYear());
	let viewMonth = $state(new Date().getMonth());

	function formatDisplayValue(iso: string, fmt: DateFormatPreference = resolvedDateFormat): string {
		if (!iso) return '';
		return parseIsoParts(iso) ? formatCalendarDate(iso, fmt) : iso;
	}

	$effect(() => {
		draftText = formatDisplayValue(value, resolvedDateFormat);
	});

	$effect(() => {
		if (open) {
			onopen?.();
			const anchor = parseIsoParts(value) ?? parseIsoParts(max ?? '') ?? todayParts;
			viewYear = anchor.year;
			viewMonth = anchor.month;
		}
	});

	const minYear = $derived(parseIsoParts(min ?? '')?.year ?? Math.min(2005, todayParts.year - 20));
	const maxYear = $derived(parseIsoParts(max ?? '')?.year ?? todayParts.year + 10);

	const yearOptions = $derived.by<SelectOption<string>[]>(() => {
		const start = Math.min(minYear, viewYear);
		const end = Math.max(maxYear, viewYear);
		const list: SelectOption<string>[] = [];
		for (let y = end; y >= start; y--) {
			list.push({ value: String(y), label: String(y) });
		}
		return list;
	});

	type CalendarCell = {
		iso: string;
		day: number;
		inMonth: boolean;
		disabled: boolean;
		isToday: boolean;
		isSelected: boolean;
	};

	const calendarDays = $derived.by<CalendarCell[]>(() => {
		const firstOfMonth = new Date(viewYear, viewMonth, 1);
		const startWeekday = firstOfMonth.getDay();
		const daysInMonth = new Date(viewYear, viewMonth + 1, 0).getDate();
		const prevMonthLastDate = new Date(viewYear, viewMonth, 0);
		const prevYear = prevMonthLastDate.getFullYear();
		const prevMonth = prevMonthLastDate.getMonth();
		const prevDays = prevMonthLastDate.getDate();

		const nextMonthDate = new Date(viewYear, viewMonth + 1, 1);
		const nextYear = nextMonthDate.getFullYear();
		const nextMonth = nextMonthDate.getMonth();

		const cells: CalendarCell[] = [];
		for (let i = startWeekday - 1; i >= 0; i--) {
			const d = prevDays - i;
			const iso = formatIso(prevYear, prevMonth, d);
			cells.push({
				iso,
				day: d,
				inMonth: false,
				disabled: Boolean((max && iso > max) || (min && iso < min)),
				isToday: iso === resolvedToday,
				isSelected: iso === value
			});
		}
		for (let d = 1; d <= daysInMonth; d++) {
			const iso = formatIso(viewYear, viewMonth, d);
			cells.push({
				iso,
				day: d,
				inMonth: true,
				disabled: Boolean((max && iso > max) || (min && iso < min)),
				isToday: iso === resolvedToday,
				isSelected: iso === value
			});
		}
		const trailing = (7 - (cells.length % 7)) % 7;
		for (let d = 1; d <= trailing; d++) {
			const iso = formatIso(nextYear, nextMonth, d);
			cells.push({
				iso,
				day: d,
				inMonth: false,
				disabled: Boolean((max && iso > max) || (min && iso < min)),
				isToday: iso === resolvedToday,
				isSelected: iso === value
			});
		}
		return cells;
	});

	const canGoNextMonth = $derived.by(() => {
		if (!max) return true;
		const nextMonthFirst = formatIso(
			viewMonth === 11 ? viewYear + 1 : viewYear,
			(viewMonth + 1) % 12,
			1
		);
		return nextMonthFirst <= max;
	});

	const canGoPrevMonth = $derived.by(() => {
		if (!min) return true;
		const prevMonthLast = new Date(viewYear, viewMonth, 0);
		const prevIso = formatIso(
			prevMonthLast.getFullYear(),
			prevMonthLast.getMonth(),
			prevMonthLast.getDate()
		);
		return prevIso >= min;
	});

	const canPickToday = $derived(
		!(max && resolvedToday > max) && !(min && resolvedToday < min)
	);

	function stepMonth(delta: -1 | 1) {
		const next = new Date(viewYear, viewMonth + delta, 1);
		viewYear = next.getFullYear();
		viewMonth = next.getMonth();
	}

	function syncInput(next: string) {
		draftText = next;
		if (inputEl && inputEl.value !== next) {
			inputEl.value = next;
		}
	}

	function commitDate(nextIso: string) {
		const trimmed = nextIso.trim();
		if (trimmed === '') {
			value = '';
			syncInput('');
			onchange?.('');
			return;
		}
		const parsed = parseIsoParts(trimmed);
		if (!parsed) {
			// Restore committed value when input is not a valid date
			syncInput(formatDisplayValue(value));
			return;
		}
		if (onchange) {
			onchange(trimmed);
			// Sync display with whatever the parent kept (e.g. parent may reject future dates)
			syncInput(formatDisplayValue(value));
		} else {
			value = trimmed;
			syncInput(formatDisplayValue(trimmed));
		}
	}

	function handleInput(e: Event) {
		const next = (e.currentTarget as HTMLInputElement).value;
		draftText = next;
		const trimmed = next.trim();
		if (trimmed === '') {
			commitDate('');
			return;
		}
		const parsedIso = parseCalendarDateInput(trimmed, resolvedDateFormat, { strict: true });
		if (parsedIso !== null) {
			commitDate(parsedIso);
		}
	}

	function handleChange(e: Event) {
		const next = (e.currentTarget as HTMLInputElement).value.trim();
		if (next === '') {
			commitDate('');
			return;
		}
		const parsedIso = parseCalendarDateInput(next, resolvedDateFormat);
		if (parsedIso !== null) {
			commitDate(parsedIso);
		} else {
			syncInput(formatDisplayValue(value));
		}
	}

	function handleInputKeydown(e: KeyboardEvent) {
		if (e.key === 'ArrowDown' && !open && !disabled) {
			e.preventDefault();
			open = true;
		} else if (e.key === 'Enter') {
			e.preventDefault();
			const trimmed = draftText.trim();
			if (trimmed === '') {
				commitDate('');
			} else {
				const parsedIso = parseCalendarDateInput(trimmed, resolvedDateFormat);
				if (parsedIso !== null) {
					commitDate(parsedIso);
				} else {
					syncInput(formatDisplayValue(value));
				}
			}
		}
	}

	function selectDay(cell: CalendarCell) {
		if (cell.disabled) return;
		open = false;
		commitDate(cell.iso);
		inputEl?.focus();
	}

	function selectToday() {
		if (!canPickToday) return;
		open = false;
		commitDate(resolvedToday);
		inputEl?.focus();
	}

	function clearDate() {
		open = false;
		commitDate('');
		inputEl?.focus();
	}

	function formatAccessibleDay(iso: string): string {
		const parts = parseIsoParts(iso);
		if (!parts) return iso;
		const weekday = WEEKDAY_LONG[new Date(parts.year, parts.month, parts.day).getDay()];
		const monthName = MONTHS[parts.month]?.label ?? '';
		if (resolvedDateFormat === 'iso') {
			return `${weekday}, ${iso}`;
		}
		if (resolvedDateFormat === 'dmy') {
			return `${weekday}, ${parts.day} ${monthName} ${parts.year}`;
		}
		return `${weekday}, ${monthName} ${parts.day}, ${parts.year}`;
	}
</script>

<Popover.Root bind:open>
	{#if compact}
		<Popover.Trigger
			{id}
			type="button"
			{disabled}
			aria-label={ariaLabel}
			aria-busy={busy || undefined}
			title={value ? `${ariaLabel}: ${formatDisplayValue(value)}` : ariaLabel}
			class={cn(
				'inline-flex h-9 w-9 shrink-0 cursor-pointer items-center justify-center rounded-lg border transition-[border-color,background-color,color] duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-50',
				value
					? 'border-cyan/50 bg-cyan-soft/35 text-cyan-hi hover:border-cyan/70'
					: 'border-input-border bg-surface text-fg-muted hover:border-border-strong hover:text-fg-primary',
				className
			)}
		>
			<Calendar aria-hidden="true" class="h-4 w-4" />
		</Popover.Trigger>
	{:else}
		<div
			class={cn(
				'relative h-9 items-center rounded-lg border border-input-border bg-surface transition-[border-color,box-shadow] duration-150 focus-within:border-focus-ring focus-within:ring-2 focus-within:ring-focus-ring',
				fullWidth ? 'flex w-full' : 'inline-flex',
				disabled && 'opacity-50',
				className
			)}
		>
			<input
				{id}
				bind:this={inputEl}
				type="text"
				inputmode={resolvedDateFormat === 'mdy' ? 'text' : 'numeric'}
				autocomplete="off"
				spellcheck="false"
				{max}
				{min}
				{disabled}
				placeholder={resolvedPlaceholder}
				aria-label={ariaLabel}
				aria-busy={busy || undefined}
				value={draftText}
				onfocus={() => onopen?.()}
				onpointerdown={() => onopen?.()}
				oninput={handleInput}
				onchange={handleChange}
				onkeydown={handleInputKeydown}
				class={cn(
					'h-full bg-transparent py-1 pr-1 pl-2.5 font-mono text-sm tabular-nums text-fg-primary placeholder:text-fg-muted focus:outline-none',
					fullWidth ? 'min-w-0 flex-1' : resolvedDateFormat === 'mdy' ? 'w-[8.5rem]' : 'w-[7.5rem]'
				)}
			/>
			<Popover.Trigger
				type="button"
				{disabled}
				aria-label="Open calendar"
				class="mr-1 inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none"
			>
				<Calendar aria-hidden="true" class="h-3.5 w-3.5" />
			</Popover.Trigger>
		</div>
	{/if}

	<Popover.Portal>
		<Popover.Content
			side="bottom"
			align="end"
			sideOffset={6}
			collisionPadding={12}
			avoidCollisions
			class="miru-popover z-[60] w-[18.5rem] rounded-xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none"
		>
			<!-- Header: Prev · Month/Year Selects · Next -->
			<div class="flex items-center justify-between gap-1.5 pb-2.5">
				<button
					type="button"
					aria-label="Previous month"
					disabled={!canGoPrevMonth}
					onclick={() => stepMonth(-1)}
					class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-lg border border-border text-fg-secondary transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-40"
				>
					<ChevronLeft aria-hidden="true" class="h-4 w-4" />
				</button>

				<div class="flex min-w-0 flex-1 items-center gap-1">
					<Select
						ariaLabel="Month"
						size="sm"
						surface="canvas"
						options={MONTHS}
						value={String(viewMonth)}
						onchange={(next) => (viewMonth = Number(next))}
						class="min-w-0 flex-1"
						contentClass="min-w-[8.5rem]"
					/>
					<Select
						ariaLabel="Year"
						size="sm"
						surface="canvas"
						mono
						options={yearOptions}
						value={String(viewYear)}
						onchange={(next) => (viewYear = Number(next))}
						fullWidth={false}
						class="w-[4.75rem] shrink-0"
						contentClass="min-w-[5.5rem]"
					/>
				</div>

				<button
					type="button"
					aria-label="Next month"
					disabled={!canGoNextMonth}
					onclick={() => stepMonth(1)}
					class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-lg border border-border text-fg-secondary transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-40"
				>
					<ChevronRight aria-hidden="true" class="h-4 w-4" />
				</button>
			</div>

			<!-- Weekday headers -->
			<div role="row" class="grid grid-cols-7 gap-0.5 pb-1 text-center">
				{#each WEEKDAYS as wd (wd)}
					<span class="py-1 font-heading text-xs font-medium text-fg-muted">{wd}</span>
				{/each}
			</div>

			<!-- Day Grid -->
			<div role="grid" aria-label="Calendar dates" class="grid grid-cols-7 gap-0.5">
				{#each calendarDays as cell (cell.iso)}
					<button
						type="button"
						disabled={cell.disabled}
						aria-label={formatAccessibleDay(cell.iso)}
						aria-pressed={cell.isSelected}
						aria-current={cell.isToday ? 'date' : undefined}
						data-date={cell.iso}
						onclick={() => selectDay(cell)}
						class={cn(
							'inline-flex h-8 w-full cursor-pointer items-center justify-center rounded-lg font-mono text-xs tabular-nums transition-[background-color,color,border-color] duration-150 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-30',
							cell.isSelected
								? 'bg-primary font-semibold text-primary-fg hover:bg-primary/90'
								: cell.isToday
									? 'border border-cyan/60 bg-cyan-soft/45 font-semibold text-cyan-hi hover:bg-cyan-soft/75'
									: cell.inMonth
										? 'text-fg-primary hover:bg-elevated'
										: 'text-fg-muted/65 hover:bg-elevated/60 hover:text-fg-secondary'
						)}
					>
						{cell.day}
					</button>
				{/each}
			</div>

			<!-- Footer: Today + Clear -->
			<div class="mt-2.5 flex items-center justify-between gap-2 border-t border-border pt-2.5">
				<button
					type="button"
					disabled={!canPickToday}
					onclick={selectToday}
					class="inline-flex h-7 cursor-pointer items-center rounded-md px-2 font-heading text-xs font-semibold text-cyan-hi transition-colors hover:bg-elevated focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-40"
				>
					Today
				</button>
				{#if value}
					<button
						type="button"
						onclick={clearDate}
						class="inline-flex h-7 cursor-pointer items-center rounded-md px-2 font-heading text-xs font-medium text-fg-secondary transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					>
						Clear
					</button>
				{/if}
			</div>
		</Popover.Content>
	</Popover.Portal>
</Popover.Root>
