<script lang="ts">
	import { tick } from 'svelte';
	import { Popover } from 'bits-ui';
	import Calendar from '@lucide/svelte/icons/calendar';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import type { DateFormatPreference } from '$api/types';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import {
		dateFormatPlaceholder,
		formatCalendarDate,
		parseCalendarDateInput
	} from '$lib/format/datetime';
	import { popoverIn, popoverOut } from '$lib/motion';
	import { cn } from '$lib/utils';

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
		invalid?: boolean;
		describedBy?: string;
		disabled?: boolean;
		/** Stretch to fill container width (default false for compact inline filter bars). */
		fullWidth?: boolean;
		/** Render as a compact calendar trigger button (useful for mobile toolbars). */
		compact?: boolean;
		/** Optional visible label shown beside the calendar icon when `compact` is true. */
		compactLabel?: string;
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
		invalid = false,
		describedBy,
		disabled = false,
		fullWidth = false,
		compact = false,
		compactLabel,
		onopen,
		class: className = ''
	}: Props = $props();

	let open = $state(false);
	let inputEl: HTMLInputElement | undefined = $state();
	let gridEl: HTMLDivElement | undefined = $state();
	let draftText = $state('');
	let focusedIso = $state('');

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

	let lastValue: string | null = null;
	let lastDateFormat: DateFormatPreference | null = null;
	$effect(() => {
		const nextVal = value;
		const nextFmt = resolvedDateFormat;
		if (nextVal !== lastValue || nextFmt !== lastDateFormat || !invalid) {
			lastValue = nextVal;
			lastDateFormat = nextFmt;
			draftText = formatDisplayValue(nextVal, nextFmt);
		}
	});

	function handleOpenChange(nextOpen: boolean) {
		open = nextOpen;
		if (nextOpen) {
			onopen?.();
			const anchor = parseIsoParts(value) ?? parseIsoParts(max ?? '') ?? todayParts;
			viewYear = anchor.year;
			viewMonth = anchor.month;
			const anchorIso = formatIso(anchor.year, anchor.month, anchor.day);
			focusedIso = clampIsoToBounds(anchorIso);
		}
	}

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

	const calendarWeeks = $derived.by<CalendarCell[][]>(() => {
		const weeks: CalendarCell[][] = [];
		for (let i = 0; i < calendarDays.length; i += 7) {
			weeks.push(calendarDays.slice(i, i + 7));
		}
		return weeks;
	});

	const activeFocusIso = $derived.by(() => {
		const focusedCell = calendarDays.find((c) => c.iso === focusedIso && !c.disabled);
		if (focusedCell) return focusedCell.iso;
		const selectedCell = calendarDays.find((c) => c.isSelected && !c.disabled);
		if (selectedCell) return selectedCell.iso;
		const todayCell = calendarDays.find((c) => c.isToday && !c.disabled);
		if (todayCell) return todayCell.iso;
		const firstInMonth = calendarDays.find((c) => c.inMonth && !c.disabled);
		if (firstInMonth) return firstInMonth.iso;
		return calendarDays.find((c) => !c.disabled)?.iso ?? '';
	});

	function clampIsoToBounds(iso: string): string {
		if (max && iso > max) return max;
		if (min && iso < min) return min;
		return iso;
	}

	async function focusCalendarDate(targetDate: Date) {
		const rawIso = formatIso(
			targetDate.getFullYear(),
			targetDate.getMonth(),
			targetDate.getDate()
		);
		const clampedIso = clampIsoToBounds(rawIso);
		const clampedParts = parseIsoParts(clampedIso);
		if (!clampedParts) return;
		viewYear = clampedParts.year;
		viewMonth = clampedParts.month;
		focusedIso = clampedIso;
		await tick();
		gridEl?.querySelector<HTMLButtonElement>(`button[data-date="${clampedIso}"]`)?.focus();
	}

	function handleDayKeydown(e: KeyboardEvent, cell: CalendarCell) {
		const parts = parseIsoParts(cell.iso);
		if (!parts) return;
		const current = new Date(parts.year, parts.month, parts.day);
		let next: Date | null = null;
		switch (e.key) {
			case 'ArrowLeft':
				next = new Date(parts.year, parts.month, parts.day - 1);
				break;
			case 'ArrowRight':
				next = new Date(parts.year, parts.month, parts.day + 1);
				break;
			case 'ArrowUp':
				next = new Date(parts.year, parts.month, parts.day - 7);
				break;
			case 'ArrowDown':
				next = new Date(parts.year, parts.month, parts.day + 7);
				break;
			case 'Home':
				next = new Date(parts.year, parts.month, parts.day - current.getDay());
				break;
			case 'End':
				next = new Date(parts.year, parts.month, parts.day + (6 - current.getDay()));
				break;
			case 'PageUp': {
				const targetMonth = e.shiftKey ? parts.month : parts.month - 1;
				const targetYear = e.shiftKey ? parts.year - 1 : parts.year;
				const lastDay = new Date(targetYear, targetMonth + 1, 0).getDate();
				next = new Date(targetYear, targetMonth, Math.min(parts.day, lastDay));
				break;
			}
			case 'PageDown': {
				const targetMonth = e.shiftKey ? parts.month : parts.month + 1;
				const targetYear = e.shiftKey ? parts.year + 1 : parts.year;
				const lastDay = new Date(targetYear, targetMonth + 1, 0).getDate();
				next = new Date(targetYear, targetMonth, Math.min(parts.day, lastDay));
				break;
			}
		}
		if (!next) return;
		e.preventDefault();
		void focusCalendarDate(next);
	}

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

	function commitDate(nextIso: string, options: { preserveRejectedDraft?: boolean } = {}) {
		const trimmed = nextIso.trim();
		if (trimmed === '') {
			const hadValue = value !== '';
			const hadInvalid = invalid;
			value = '';
			syncInput('');
			if (hadValue || hadInvalid) {
				onchange?.('');
			}
			return;
		}
		const parsed = parseIsoParts(trimmed);
		if (!parsed) {
			// Restore committed value when input is not a valid date
			syncInput(formatDisplayValue(value));
			return;
		}
		if (onchange) {
			const prevValue = value;
			onchange(trimmed);
			const rejected = value === prevValue && trimmed !== prevValue;
			if (rejected && options.preserveRejectedDraft) {
				// Keep the user's entered text visible so validation errors stay anchored and Enter does not wipe them
				return;
			}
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
			commitDate(parsedIso, { preserveRejectedDraft: true });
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
			commitDate(parsedIso, { preserveRejectedDraft: true });
		} else {
			syncInput(formatDisplayValue(value));
		}
	}

	function handleInputKeydown(e: KeyboardEvent) {
		if (e.key === 'ArrowDown' && !open && !disabled) {
			e.preventDefault();
			handleOpenChange(true);
		} else if (e.key === 'Enter') {
			e.preventDefault();
			const trimmed = draftText.trim();
			if (trimmed === '') {
				if (value !== '') {
					commitDate('');
				}
			} else {
				const parsedIso = parseCalendarDateInput(trimmed, resolvedDateFormat);
				if (parsedIso !== null) {
					commitDate(parsedIso, { preserveRejectedDraft: true });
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
		inputEl?.focus({ preventScroll: true });
	}

	function selectToday() {
		if (!canPickToday) return;
		open = false;
		commitDate(resolvedToday);
		inputEl?.focus({ preventScroll: true });
	}

	function clearDate() {
		open = false;
		commitDate('');
		inputEl?.focus({ preventScroll: true });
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

<Popover.Root {open} onOpenChange={handleOpenChange}>
	<div
		class={cn(
			'relative items-center rounded-lg border bg-surface transition-[border-color,box-shadow,background-color] duration-150',
			compact
				? cn(
						'inline-flex shrink-0 justify-center',
						compactLabel ? '' : '',
						invalid
							? 'border-danger/70 bg-danger-soft/35'
							: value
								? 'border-accent/50 bg-accent-soft/35 hover:border-accent/70'
								: 'border-input-border hover:border-border-strong'
					)
				: cn(
						'h-11 focus-within:border-focus-ring focus-within:ring-2 focus-within:ring-focus-ring sm:h-9',
						invalid ? 'border-danger/70' : 'border-input-border',
						fullWidth ? 'flex w-full' : 'inline-flex'
					),
			disabled && 'opacity-50',
			className
		)}
	>
		{#if !compact}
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
				aria-invalid={invalid || undefined}
				aria-describedby={describedBy || undefined}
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
		{/if}
		<Popover.Trigger
			type="button"
			{disabled}
			aria-label={compact ? ariaLabel : 'Open calendar'}
			aria-busy={compact ? busy || undefined : undefined}
			title={compact ? (value ? `${ariaLabel}: ${formatDisplayValue(value)}` : ariaLabel) : undefined}
			class={cn(
				'inline-flex shrink-0 cursor-pointer items-center justify-center transition-colors focus-visible:outline-2 focus-visible:outline-focus-ring disabled:pointer-events-none',
				compact
					? cn(
							'min-h-11 gap-1.5 rounded-[7px] text-sm font-medium focus-visible:outline-offset-2 sm:min-h-9',
							compactLabel ? 'px-2.5' : 'w-11 sm:w-9',
							value ? 'text-accent-hi' : 'text-fg-primary hover:text-fg-primary'
						)
					: 'mr-1 h-9 w-9 rounded-sm text-fg-muted hover:bg-elevated hover:text-fg-primary focus-visible:outline-offset-1 sm:h-7 sm:w-7'
			)}
		>
			<Calendar
				aria-hidden="true"
				class={cn(
					compact ? 'h-3.5 w-3.5 shrink-0' : 'h-3.5 w-3.5',
					compact && !value && 'text-fg-muted'
				)}
			/>
			{#if compact && compactLabel}
				<span>{compactLabel}</span>
			{/if}
		</Popover.Trigger>
	</div>

	<Popover.Portal>
		<Popover.Content
			forceMount
			side="bottom"
			align="end"
			sideOffset={6}
			collisionPadding={12}
			avoidCollisions
			aria-label={`${ariaLabel} calendar`}
			class="miru-popover z-[60] w-[18.5rem] rounded-[20px] border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none"
		>
			{#snippet child({ wrapperProps, props, open: isOpen })}
				{#if isOpen}
					<div {...wrapperProps}>
						<div {...props} data-miru-transition="js" in:popoverIn out:popoverOut>
							<!-- Header: Prev · Month/Year Selects · Next -->
							<div class="flex items-center justify-between gap-1.5 pb-2.5">
								<button
									type="button"
									aria-label="Previous month"
									disabled={!canGoPrevMonth}
									onclick={() => stepMonth(-1)}
									class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-lg border border-input-border text-fg-secondary transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-40"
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
									class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-lg border border-input-border text-fg-secondary transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-40"
								>
									<ChevronRight aria-hidden="true" class="h-4 w-4" />
								</button>
							</div>

							<!-- Calendar Grid: weekday header row + 7-day week rows -->
							<div bind:this={gridEl} role="grid" aria-label="Calendar dates" class="flex flex-col gap-0.5">
								<div role="row" class="grid grid-cols-7 gap-0.5 pb-1 text-center">
									{#each WEEKDAYS as wd, idx (wd)}
										<span
											role="columnheader"
											aria-label={WEEKDAY_LONG[idx]}
											class="py-1 font-heading text-xs font-medium text-fg-muted"
										>
											{wd}
										</span>
									{/each}
								</div>

								{#each calendarWeeks as week, weekIdx (week[0]?.iso ?? weekIdx)}
									<div role="row" class="grid grid-cols-7 gap-0.5">
										{#each week as cell (cell.iso)}
											<div role="gridcell" aria-selected={cell.isSelected}>
												<button
													type="button"
													disabled={cell.disabled}
													tabindex={cell.iso === activeFocusIso ? 0 : -1}
													aria-label={formatAccessibleDay(cell.iso)}
													aria-pressed={cell.isSelected}
													aria-current={cell.isToday ? 'date' : undefined}
													data-date={cell.iso}
													onclick={() => selectDay(cell)}
													onfocus={() => (focusedIso = cell.iso)}
													onkeydown={(e) => handleDayKeydown(e, cell)}
													class={cn(
														'inline-flex h-8 w-full cursor-pointer items-center justify-center rounded-lg font-mono text-xs tabular-nums transition-[background-color,color,border-color] duration-150 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-30',
														cell.isSelected
															? 'bg-primary font-semibold text-primary-fg hover:bg-primary/90'
															: cell.isToday
																? 'border border-accent/60 bg-accent-soft/45 font-semibold text-accent-hi hover:bg-accent-soft/75'
																: cell.inMonth
																	? 'text-fg-primary hover:bg-elevated'
																	: 'text-fg-muted/65 hover:bg-elevated/60 hover:text-fg-secondary'
													)}
												>
													{cell.day}
												</button>
											</div>
										{/each}
									</div>
								{/each}
							</div>

							<!-- Footer: Today + Clear -->
							<div class="mt-2.5 flex items-center justify-between gap-2 border-t border-border pt-2.5">
								<button
									type="button"
									disabled={!canPickToday}
									onclick={selectToday}
									class="inline-flex h-7 cursor-pointer items-center rounded-md px-2 font-heading text-xs font-semibold text-accent-hi transition-colors hover:bg-elevated focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-40"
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
						</div>
					</div>
				{/if}
			{/snippet}
		</Popover.Content>
	</Popover.Portal>
</Popover.Root>
