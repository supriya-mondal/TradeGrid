import { memo, useEffect, useId, useMemo, useRef, useState } from 'react';
import { formatPrice } from '../format';
import type {
  BucketBarrierMode,
  BucketPriceTrigger,
  BucketPreviewResponse,
  EntryBucketSnapshot,
  IndexQuote,
  Instrument,
  InstrumentChainResponse,
  InstrumentQuote,
  LiveDepthSnapshot,
  ManagedPosition,
  TriggerConditionType,
  UnderlyingInfo,
  WaveLegSlice,
  WaveLegStatus,
} from '../types';

interface SliceEditState {
  bucketId: string;
  waveLegId: string;
  tradingSymbol: string;
  side: 'BUY' | 'SELL';
  status: WaveLegStatus;
  limitPrice: string;
  lots: number;
  useChaser: boolean;
  saving: boolean;
  error: string | null;
}

interface EntryBucketPanelProps {
  buckets: EntryBucketSnapshot[];
  openPositions: ManagedPosition[];
  indices?: IndexQuote[];
  kiteConnected?: boolean;
  liveMarketClosed?: boolean;
  subscribeDepth?: (listener: (updates: LiveDepthSnapshot[]) => void) => () => void;
  onUpdated: () => void;
}

interface StrikeRow {
  strike: number;
  ce?: Instrument;
  pe?: Instrument;
}

function formatExpiryOption(isoDate: string): string {
  try {
    const dt = new Date(`${isoDate}T00:00:00`);
    if (Number.isNaN(dt.getTime())) return isoDate;
    return dt.toLocaleDateString('en-IN', {
      day: '2-digit',
      month: 'short',
      year: 'numeric',
      weekday: 'short',
    });
  } catch {
    return isoDate;
  }
}

function formatExpiryShortOption(isoDate: string): string {
  try {
    const dt = new Date(`${isoDate}T00:00:00`);
    if (Number.isNaN(dt.getTime())) return isoDate;
    const day = dt.getDate();
    const mon = dt.toLocaleString('en-US', { month: 'short' });
    return `${day} ${mon}`;
  } catch {
    return isoDate;
  }
}

function gcd(a: number, b: number): number {
  let x = Math.abs(Math.round(a));
  let y = Math.abs(Math.round(b));
  while (y !== 0) {
    const t = y;
    y = x % y;
    x = t;
  }
  return x || 1;
}

function detectStrategyName(
  legs: Array<{ side: 'BUY' | 'SELL'; optionType: 'CE' | 'PE'; strike?: number; expiry?: string }>,
): string | null {
  if (legs.length === 0) return null;
  if (legs.length === 1) {
    const [a] = legs;
    if (a.side === 'BUY') return a.optionType === 'CE' ? 'Long Call' : 'Long Put';
    return a.optionType === 'CE' ? 'Short Call' : 'Short Put';
  }
  if (legs.length === 2) {
    const [a, b] = legs;
    if (a.expiry && b.expiry && a.expiry !== b.expiry && a.optionType === b.optionType && a.strike === b.strike && a.side !== b.side) {
      return 'Calendar Spread';
    }
    if (a.optionType === 'CE' && b.optionType === 'CE' && a.side !== b.side && a.strike != null && b.strike != null) {
      const buyLeg = a.side === 'BUY' ? a : b;
      const sellLeg = a.side === 'SELL' ? a : b;
      if (buyLeg.strike! < sellLeg.strike!) return 'Bull Call Spread';
      if (buyLeg.strike! > sellLeg.strike!) return 'Bear Call Spread';
    }
    if (a.optionType === 'PE' && b.optionType === 'PE' && a.side !== b.side && a.strike != null && b.strike != null) {
      const buyLeg = a.side === 'BUY' ? a : b;
      const sellLeg = a.side === 'SELL' ? a : b;
      if (buyLeg.strike! < sellLeg.strike!) return 'Bull Put Spread';
      if (buyLeg.strike! > sellLeg.strike!) return 'Bear Put Spread';
    }
    if (a.optionType !== b.optionType && a.side === b.side) {
      if (a.strike != null && b.strike != null && a.strike === b.strike) {
        return a.side === 'BUY' ? 'Long Straddle' : 'Short Straddle';
      }
      return a.side === 'BUY' ? 'Long Strangle' : 'Short Strangle';
    }
  }
  if (legs.length === 4) {
    const sells = legs.filter((l) => l.side === 'SELL');
    const buys = legs.filter((l) => l.side === 'BUY');
    if (sells.length === 2 && buys.length === 2) {
      const sellCe = sells.find((l) => l.optionType === 'CE');
      const sellPe = sells.find((l) => l.optionType === 'PE');
      if (sellCe && sellPe && sellCe.strike != null && sellPe.strike != null) {
        if (sellCe.strike === sellPe.strike) return 'Iron Fly';
        return 'Iron Condor';
      }
    }
  }
  return null;
}

function inferOptionTypeFromSymbol(symbol: string): 'CE' | 'PE' {
  return symbol.toUpperCase().endsWith('PE') ? 'PE' : 'CE';
}

const TRIGGER_UNDERLYINGS = ['NIFTY', 'SENSEX', 'BANKNIFTY', 'INDIA VIX'] as const;

function findIndexQuote(indices: IndexQuote[] | undefined, underlying: string): IndexQuote | undefined {
  if (!indices || indices.length === 0) return undefined;
  const key = underlying.trim().toUpperCase();
  const symbolMap: Record<string, string> = {
    NIFTY: 'NSE:NIFTY 50',
    SENSEX: 'BSE:SENSEX',
    BANKNIFTY: 'NSE:NIFTY BANK',
    'INDIA VIX': 'NSE:INDIA VIX',
  };
  const targetSym = symbolMap[key];
  return indices.find((q) => q.symbol === targetSym || q.label.toUpperCase() === key);
}

function formatTriggerDuration(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) return '0s';
  if (ms < 1000) return `${Math.round(ms)}ms`;
  const totalSec = Math.floor(ms / 1000);
  const mins = Math.floor(totalSec / 60);
  const secs = totalSec % 60;
  if (mins > 0 && secs > 0) return `${mins}m ${secs}s`;
  if (mins > 0) return `${mins}m`;
  return `${secs}s`;
}

function formatTriggerRule(trigger: BucketPriceTrigger): string {
  const fmt = (v: number | null) =>
    v != null ? v.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) : '0.00';
  const condText =
    trigger.condition === 'ABOVE_OR_EQUAL'
      ? `${trigger.underlying} ≥ ${fmt(trigger.thresholdPrice)}`
      : trigger.condition === 'BELOW_OR_EQUAL'
        ? `${trigger.underlying} ≤ ${fmt(trigger.thresholdPrice)}`
        : `${trigger.underlying} ${fmt(trigger.rangeMin)} – ${fmt(trigger.rangeMax)}`;
  return trigger.sustainDurationMs > 0
    ? `${condText} for ${formatTriggerDuration(trigger.sustainDurationMs)}`
    : `${condText} (instant)`;
}

interface DraftLeg {
  id: string;
  selected: boolean;
  tradingSymbol: string;
  expiry?: string;
  strike?: number;
  optionType?: 'CE' | 'PE';
  product: 'NRML' | 'MIS';
  side: 'BUY' | 'SELL';
  lots: number;
  desiredLimitPrice: string;
  priceLocked?: boolean;
}

const DEFAULT_LEGS: DraftLeg[] = [
  {
    id: 'leg-1',
    selected: true,
    tradingSymbol: 'NIFTY27000CE',
    strike: 27000,
    optionType: 'CE',
    product: 'NRML',
    side: 'BUY',
    lots: 1,
    desiredLimitPrice: '43.00',
    priceLocked: false,
  },
  {
    id: 'leg-2',
    selected: true,
    tradingSymbol: 'NIFTY26000CE',
    strike: 26000,
    optionType: 'CE',
    product: 'NRML',
    side: 'SELL',
    lots: 1,
    desiredLimitPrice: '128.00',
    priceLocked: false,
  },
];

export const EntryBucketPanel = memo(function EntryBucketPanel({
  buckets,
  openPositions,
  indices,
  kiteConnected = false,
  liveMarketClosed = false,
  subscribeDepth,
  onUpdated,
}: EntryBucketPanelProps) {
  const triggerUnderlyingId = useId();
  const triggerConditionId = useId();
  const triggerTargetId = useId();
  const triggerMinId = useId();
  const triggerMaxId = useId();
  const triggerSustainId = useId();
  const triggerUnitId = useId();
  const triggerErrorId = useId();

  const dupDialogRef = useRef<HTMLDialogElement>(null);
  const [duplicateNotice, setDuplicateNotice] = useState<string[] | null>(null);
  const [builderOpen, setBuilderOpen] = useState(false);
  const [underlyings, setUnderlyings] = useState<UnderlyingInfo[]>([]);
  const [selectedUnderlying, setSelectedUnderlying] = useState('NIFTY');
  const [selectedExpiry, setSelectedExpiry] = useState('');
  const [atmInput, setAtmInput] = useState('');
  const [chain, setChain] = useState<InstrumentChainResponse | null>(null);
  const [chainsByExpiry, setChainsByExpiry] = useState<Record<string, InstrumentChainResponse>>({});
  const [loadingChain, setLoadingChain] = useState(false);

  const [legs, setLegs] = useState<DraftLeg[]>(DEFAULT_LEGS);
  const [sequential, setSequential] = useState(true);
  const [barrierMode, setBarrierMode] = useState<BucketBarrierMode>('BUCKET_BARRIER');
  const [triggerEnabled, setTriggerEnabled] = useState(false);
  const [triggerUnderlying, setTriggerUnderlying] = useState('NIFTY');
  const [triggerUnderlyingCustom, setTriggerUnderlyingCustom] = useState(false);
  const [triggerCondition, setTriggerCondition] = useState<TriggerConditionType>('ABOVE_OR_EQUAL');
  const [triggerThreshold, setTriggerThreshold] = useState('');
  const [triggerRangeMin, setTriggerRangeMin] = useState('');
  const [triggerRangeMax, setTriggerRangeMax] = useState('');
  const [sustainValue, setSustainValue] = useState('30');
  const [sustainUnit, setSustainUnit] = useState<'sec' | 'min'>('sec');
  const [useChaserOnTrigger, setUseChaserOnTrigger] = useState(false);
  const [triggerFieldError, setTriggerFieldError] = useState<string | null>(null);
  const [preview, setPreview] = useState<BucketPreviewResponse | null>(null);
  const [previewError, setPreviewError] = useState<string | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [quotesBySymbol, setQuotesBySymbol] = useState<Record<string, InstrumentQuote>>({});
  const [openPickerLegId, setOpenPickerLegId] = useState<string | null>(null);
  const [pickerSearch, setPickerSearch] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [cancellingId, setCancellingId] = useState<string | null>(null);
  const [editingBucketId, setEditingBucketId] = useState<string | null>(null);
  const [editingSlice, setEditingSlice] = useState<SliceEditState | null>(null);

  const builderRef = useRef<HTMLDivElement>(null);
  const pickerContainerRef = useRef<HTMLDivElement>(null);
  const pickerSearchInputRef = useRef<HTMLInputElement>(null);
  const activeStrikeRowRef = useRef<HTMLDivElement>(null);
  const selectAllRef = useRef<HTMLInputElement>(null);
  const focusedPriceLegIdRef = useRef<string | null>(null);
  const trackedSymbolsSetRef = useRef<Set<string>>(new Set());

  const selectedLegs = useMemo(() => legs.filter((l) => l.selected), [legs]);
  const selectedLegsRef = useRef<DraftLeg[]>(selectedLegs);
  selectedLegsRef.current = selectedLegs;

  useEffect(() => {
    if (selectAllRef.current) {
      selectAllRef.current.indeterminate =
        selectedLegs.length > 0 && selectedLegs.length < legs.length;
    }
  }, [selectedLegs.length, legs.length]);

  useEffect(() => {
    if (!builderOpen) return;
    const controller = new AbortController();
    fetch('/api/v1/instruments/underlyings', { signal: controller.signal })
      .then((res) => (res.ok ? res.json() : []))
      .then((list: UnderlyingInfo[]) => {
        setUnderlyings(list);
        if (list.length > 0) {
          const current =
            list.find((u) => u.underlying === selectedUnderlying) ??
            list.find((u) => u.underlying === 'NIFTY') ??
            list[0];
          if (current.underlying !== selectedUnderlying) {
            setSelectedUnderlying(current.underlying);
            setSelectedExpiry(current.expiries[0] ?? '');
            setAtmInput(current.atmStrike ? String(current.atmStrike) : '');
          } else {
            if (!selectedExpiry || !current.expiries.includes(selectedExpiry)) {
              setSelectedExpiry(current.expiries[0] ?? '');
            }
            if (!atmInput && current.atmStrike) {
              setAtmInput(String(current.atmStrike));
            }
          }
        }
      })
      .catch((err) => {
        if (err instanceof Error && err.name === 'AbortError') return;
      });
    return () => controller.abort();
  }, [builderOpen, kiteConnected]);

  useEffect(() => {
    if (!builderOpen || !selectedUnderlying) return;
    const controller = new AbortController();
    setLoadingChain(true);

    const params = new URLSearchParams({
      underlying: selectedUnderlying,
      strikesAroundAtm: '20',
    });
    if (selectedExpiry) {
      params.set('expiry', selectedExpiry);
    }
    const atmNum = Number(atmInput);
    if (atmInput.trim() !== '' && Number.isFinite(atmNum) && atmNum > 0) {
      params.set('atmOverride', String(atmNum));
    }

    fetch(`/api/v1/instruments/chain?${params.toString()}`, { signal: controller.signal })
      .then((res) => (res.ok ? res.json() : null))
      .then((data: InstrumentChainResponse | null) => {
        if (!data || data.underlying !== selectedUnderlying) return;
        setChain(data);
        setChainsByExpiry((prev) => ({
          ...prev,
          [`${data.underlying}|${data.expiry ?? ''}`]: data,
        }));
        if (data.expiry && (!selectedExpiry || !data.availableExpiries.includes(selectedExpiry))) {
          setSelectedExpiry(data.expiry);
        }
        const bySymbol = new Map(data.instruments.map((i) => [i.tradingSymbol, i]));
        setLegs((prev) =>
          prev.map((leg, idx) => {
            const exact = bySymbol.get(leg.tradingSymbol);
            if (exact) {
              return {
                ...leg,
                expiry: exact.expiry ?? data.expiry ?? leg.expiry,
                strike: exact.strike,
                optionType: exact.optionType,
              };
            }
            if (data.instruments.length === 0) {
              return leg;
            }
            const shouldRemap =
              !leg.tradingSymbol.startsWith(data.underlying) ||
              (leg.expiry != null && leg.expiry === data.expiry && !editingBucketId);
            if (!shouldRemap) {
              return leg;
            }
            const targetOptType: 'CE' | 'PE' =
              leg.optionType ??
              (leg.tradingSymbol ? inferOptionTypeFromSymbol(leg.tradingSymbol) : idx % 2 === 0 ? 'CE' : 'PE');
            const sameType = data.instruments.filter((i) => i.optionType === targetOptType);
            const pool = sameType.length > 0 ? sameType : data.instruments;
            const anchorStrike =
              leg.strike != null && leg.tradingSymbol.startsWith(data.underlying)
                ? leg.strike
                : data.atmStrike;
            let best = pool[0];
            let bestDiff = Math.abs(best.strike - anchorStrike);
            for (const candidate of pool) {
              const diff = Math.abs(candidate.strike - anchorStrike);
              if (diff < bestDiff) {
                best = candidate;
                bestDiff = diff;
              }
            }
            return {
              ...leg,
              tradingSymbol: best.tradingSymbol,
              expiry: best.expiry ?? data.expiry ?? leg.expiry,
              strike: best.strike,
              optionType: best.optionType,
            };
          }),
        );
      })
      .catch((err) => {
        if (err instanceof Error && err.name === 'AbortError') return;
      })
      .finally(() => setLoadingChain(false));

    return () => controller.abort();
  }, [builderOpen, selectedUnderlying, selectedExpiry, atmInput, kiteConnected]);

  const trackedSymbolsKey = useMemo(() => {
    const symbols = new Set<string>();
    if (builderOpen) {
      for (const l of legs) {
        if (l.tradingSymbol) symbols.add(l.tradingSymbol);
      }
    }
    for (const b of buckets) {
      if (b.status === 'COMPLETED' || b.status === 'CANCELLED') continue;
      for (const w of b.waves) {
        for (const s of w.legs) {
          if (s.tradingSymbol) symbols.add(s.tradingSymbol);
        }
      }
    }
    return Array.from(symbols).sort().join(',');
  }, [builderOpen, legs, buckets]);

  trackedSymbolsSetRef.current = useMemo(
    () => new Set(trackedSymbolsKey ? trackedSymbolsKey.split(',') : []),
    [trackedSymbolsKey],
  );

  useEffect(() => {
    if (!trackedSymbolsKey) return;
    let disposed = false;

    const loadQuotes = () => {
      fetch(`/api/v1/instruments/quotes?symbols=${encodeURIComponent(trackedSymbolsKey)}`)
        .then((res) => (res.ok ? res.json() : []))
        .then((items: InstrumentQuote[]) => {
          if (disposed || !Array.isArray(items) || items.length === 0) return;
          const bySym = new Map<string, InstrumentQuote>();
          for (const q of items) {
            bySym.set(q.tradingSymbol, q);
          }
          setQuotesBySymbol((prev) => {
            const next = { ...prev };
            for (const q of items) {
              next[q.tradingSymbol] = q;
            }
            return next;
          });
          setLegs((prev) => {
            let changed = false;
            const next = prev.map((leg) => {
              if (leg.priceLocked || focusedPriceLegIdRef.current === leg.id) return leg;
              const q = bySym.get(leg.tradingSymbol);
              const px =
                (q?.ltp != null && q.ltp > 0 ? q.ltp : null) ??
                (leg.side === 'BUY' ? q?.bestAsk : q?.bestBid);
              if (px != null && px > 0) {
                const pxStr = px.toFixed(2);
                if (leg.desiredLimitPrice !== pxStr) {
                  changed = true;
                  return { ...leg, desiredLimitPrice: pxStr };
                }
              }
              return leg;
            });
            return changed ? next : prev;
          });
        })
        .catch(() => {});
    };

    loadQuotes();
    if (liveMarketClosed) {
      return () => {
        disposed = true;
      };
    }
    const timer = window.setInterval(loadQuotes, 2500);
    return () => {
      disposed = true;
      window.clearInterval(timer);
    };
  }, [trackedSymbolsKey, liveMarketClosed]);

  useEffect(() => {
    if (!subscribeDepth) return;
    return subscribeDepth((updates) => {
      if (!updates || updates.length === 0) return;
      const tracked = trackedSymbolsSetRef.current;
      if (tracked.size === 0) return;

      const relevant = updates.filter((u) => u.tradingSymbol && tracked.has(u.tradingSymbol));
      if (relevant.length === 0) return;

      const ltpBySym = new Map<string, number>();
      setQuotesBySymbol((prev) => {
        let next: Record<string, InstrumentQuote> | null = null;
        for (const snap of relevant) {
          const sym = snap.tradingSymbol;
          const existing = prev[sym];
          const nextLtp = snap.ltp > 0 ? snap.ltp : (existing?.ltp ?? null);
          const nextBid = snap.bids[0]?.price ?? existing?.bestBid ?? null;
          const nextAsk = snap.asks[0]?.price ?? existing?.bestAsk ?? null;
          if (nextLtp != null && nextLtp > 0) {
            ltpBySym.set(sym, nextLtp);
          }
          if (
            existing &&
            existing.ltp === nextLtp &&
            existing.bestBid === nextBid &&
            existing.bestAsk === nextAsk
          ) {
            continue;
          }
          if (!next) next = { ...prev };
          next[sym] = {
            ...(existing ?? { tradingSymbol: sym, bestBid: null, bestAsk: null, ltp: null, source: 'STREAM' }),
            tradingSymbol: sym,
            ltp: nextLtp,
            bestBid: nextBid,
            bestAsk: nextAsk,
          };
        }
        return next ?? prev;
      });

      if (ltpBySym.size > 0) {
        setLegs((prev) => {
          let changed = false;
          const next = prev.map((leg) => {
            if (leg.priceLocked || focusedPriceLegIdRef.current === leg.id) return leg;
            const liveLtp = ltpBySym.get(leg.tradingSymbol);
            if (liveLtp != null && liveLtp > 0) {
              const pxStr = liveLtp.toFixed(2);
              if (leg.desiredLimitPrice !== pxStr) {
                changed = true;
                return { ...leg, desiredLimitPrice: pxStr };
              }
            }
            return leg;
          });
          return changed ? next : prev;
        });
      }
    });
  }, [subscribeDepth]);

  const validateTriggerFields = (): string | null => {
    if (!triggerEnabled) return null;
    const sustainNum = Number(sustainValue);
    if (!Number.isFinite(sustainNum) || sustainNum < 0) {
      return 'Sustain duration must be 0 or greater.';
    }
    if (triggerCondition === 'IN_RANGE') {
      const minNum = Number(triggerRangeMin);
      const maxNum = Number(triggerRangeMax);
      if (!Number.isFinite(minNum) || minNum <= 0 || !Number.isFinite(maxNum) || maxNum <= 0) {
        return 'Enter valid positive Min and Max prices for the range.';
      }
      if (minNum > maxNum) {
        return 'Range Min must be less than or equal to Range Max.';
      }
      return null;
    }
    const targetNum = Number(triggerThreshold);
    if (!Number.isFinite(targetNum) || targetNum <= 0) {
      return 'Enter a valid positive Target price.';
    }
    return null;
  };

  const buildPriceTriggerPayload = (): BucketPriceTrigger | null => {
    if (!triggerEnabled) return null;
    if (validateTriggerFields() !== null) return null;
    const sustainNum = Number(sustainValue);
    const sustainDurationMs = Math.round(sustainNum * (sustainUnit === 'min' ? 60000 : 1000));
    if (triggerCondition === 'IN_RANGE') {
      return {
        underlying: triggerUnderlying,
        condition: 'IN_RANGE',
        thresholdPrice: null,
        rangeMin: Number(triggerRangeMin),
        rangeMax: Number(triggerRangeMax),
        sustainDurationMs,
      };
    }
    return {
      underlying: triggerUnderlying,
      condition: triggerCondition,
      thresholdPrice: Number(triggerThreshold),
      rangeMin: null,
      rangeMax: null,
      sustainDurationMs,
    };
  };

  const previewStructureKey = useMemo(
    () =>
      selectedLegs
        .map(
          (l) =>
            `${l.tradingSymbol}|${l.product}|${l.side}|${l.lots}|${Number(l.desiredLimitPrice) > 0 ? 1 : 0}`,
        )
        .join(';'),
    [selectedLegs],
  );

  useEffect(() => {
    const activeSelected = selectedLegsRef.current;
    if (!builderOpen || activeSelected.length === 0) {
      setPreview(null);
      setPreviewError(null);
      setPreviewLoading(false);
      return;
    }
    const valid = activeSelected.every((l) => l.lots > 0 && Number(l.desiredLimitPrice) > 0);
    if (!valid) {
      setPreview(null);
      setPreviewLoading(false);
      return;
    }
    const priceTrigger = buildPriceTriggerPayload();
    if (triggerEnabled && !priceTrigger) {
      setPreview(null);
      setPreviewLoading(false);
      return;
    }

    const controller = new AbortController();
    setPreviewLoading(true);
    const timer = window.setTimeout(() => {
      const latestSelected = selectedLegsRef.current;
      fetch('/api/v1/buckets/preview', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        signal: controller.signal,
        body: JSON.stringify({
          sequential,
          barrierMode,
          priceTrigger,
          legs: latestSelected.map((l) => ({
            tradingSymbol: l.tradingSymbol,
            product: l.product,
            side: l.side,
            lots: Number(l.lots),
            desiredLimitPrice: Number(l.desiredLimitPrice),
            useChaser: triggerEnabled && useChaserOnTrigger,
          })),
        }),
      })
        .then(async (res) => {
          if (!res.ok) {
            const body = await res.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${res.status}`);
          }
          return res.json();
        })
        .then((data: BucketPreviewResponse) => {
          setPreview(data);
          setPreviewError(null);
        })
        .catch((err) => {
          if (err instanceof Error && err.name === 'AbortError') return;
          setPreviewError(err instanceof Error ? err.message : 'Preview failed');
        })
        .finally(() => setPreviewLoading(false));
    }, 200);

    return () => {
      window.clearTimeout(timer);
      controller.abort();
      setPreviewLoading(false);
    };
  }, [
    builderOpen,
    previewStructureKey,
    sequential,
    barrierMode,
    triggerEnabled,
    triggerUnderlying,
    triggerCondition,
    triggerThreshold,
    triggerRangeMin,
    triggerRangeMax,
    sustainValue,
    sustainUnit,
    useChaserOnTrigger,
  ]);

  const handleUnderlyingChange = (nextUnderlying: string) => {
    setSelectedUnderlying(nextUnderlying);
    setChain(null);
    setChainsByExpiry({});
    setOpenPickerLegId(null);
    const info = underlyings.find((u) => u.underlying === nextUnderlying);
    setSelectedExpiry(info?.expiries[0] ?? '');
    setAtmInput(info?.atmStrike ? String(info.atmStrike) : '');
    if (!triggerUnderlyingCustom) {
      setTriggerUnderlying(nextUnderlying);
    }
  };

  const activeChain = chain?.underlying === selectedUnderlying ? chain : null;
  const chainInstruments: Instrument[] = activeChain?.instruments ?? [];

  const getChainForLeg = (leg: DraftLeg): InstrumentChainResponse | null => {
    const key = `${selectedUnderlying}|${leg.expiry ?? selectedExpiry}`;
    return chainsByExpiry[key] ?? activeChain;
  };

  const getStrikeRowsForChain = (targetChain: InstrumentChainResponse | null): StrikeRow[] => {
    const instruments = targetChain?.instruments ?? [];
    const map = new Map<number, StrikeRow>();
    for (const inst of instruments) {
      let row = map.get(inst.strike);
      if (!row) {
        row = { strike: inst.strike };
        map.set(inst.strike, row);
      }
      if (inst.optionType === 'CE') {
        row.ce = inst;
      } else {
        row.pe = inst;
      }
    }
    return Array.from(map.values()).sort((a, b) => a.strike - b.strike);
  };

  const strikeRows = useMemo<StrikeRow[]>(() => {
    return getStrikeRowsForChain(activeChain);
  }, [activeChain]);

  const ensureChainForExpiry = async (
    underlying: string,
    expiry: string,
  ): Promise<InstrumentChainResponse | null> => {
    const cacheKey = `${underlying}|${expiry}`;
    if (chainsByExpiry[cacheKey]) {
      return chainsByExpiry[cacheKey];
    }
    try {
      const params = new URLSearchParams({
        underlying,
        strikesAroundAtm: '20',
      });
      if (expiry) {
        params.set('expiry', expiry);
      }
      const atmNum = Number(atmInput);
      if (atmInput.trim() !== '' && Number.isFinite(atmNum) && atmNum > 0) {
        params.set('atmOverride', String(atmNum));
      }
      const res = await fetch(`/api/v1/instruments/chain?${params.toString()}`);
      if (!res.ok) return null;
      const data: InstrumentChainResponse | null = await res.json();
      if (!data || data.underlying !== underlying) return null;
      setChainsByExpiry((prev) => ({
        ...prev,
        [`${data.underlying}|${data.expiry ?? expiry}`]: data,
      }));
      return data;
    } catch {
      return null;
    }
  };

  const openPickerLeg = useMemo(
    () => legs.find((l) => l.id === openPickerLegId) ?? null,
    [legs, openPickerLegId],
  );
  const openPickerChain = openPickerLeg ? getChainForLeg(openPickerLeg) : activeChain;
  const openPickerStrikeRows = useMemo(
    () => getStrikeRowsForChain(openPickerChain),
    [openPickerChain],
  );

  const filteredStrikeRows = useMemo(() => {
    const q = pickerSearch.trim();
    if (!q) return openPickerStrikeRows;
    return openPickerStrikeRows.filter((r) => String(r.strike).includes(q));
  }, [openPickerStrikeRows, pickerSearch]);

  useEffect(() => {
    if (!openPickerLegId) return;
    const handlePointerDown = (e: MouseEvent) => {
      if (
        pickerContainerRef.current &&
        e.target instanceof Node &&
        !pickerContainerRef.current.contains(e.target)
      ) {
        setOpenPickerLegId(null);
      }
    };
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setOpenPickerLegId(null);
      }
    };
    document.addEventListener('mousedown', handlePointerDown);
    document.addEventListener('keydown', handleKeyDown);
    return () => {
      document.removeEventListener('mousedown', handlePointerDown);
      document.removeEventListener('keydown', handleKeyDown);
    };
  }, [openPickerLegId]);

  useEffect(() => {
    if (!openPickerLegId) return;
    const timer = window.setTimeout(() => {
      pickerSearchInputRef.current?.focus();
      activeStrikeRowRef.current?.scrollIntoView({ block: 'center' });
    }, 0);
    return () => window.clearTimeout(timer);
  }, [openPickerLegId]);

  useEffect(() => {
    const dialog = dupDialogRef.current;
    if (!dialog) return;
    if (duplicateNotice && duplicateNotice.length > 0 && !dialog.open) {
      dialog.showModal();
    } else if ((!duplicateNotice || duplicateNotice.length === 0) && dialog.open) {
      dialog.close();
    }
  }, [duplicateNotice]);

  const findDuplicateWarnings = (candidateLegs: DraftLeg[]): string[] => {
    const warnings: string[] = [];
    for (const leg of candidateLegs) {
      const match = openPositions.find(
        (pos) =>
          pos.netQty !== 0 &&
          pos.tradingSymbol === leg.tradingSymbol &&
          ((leg.side === 'BUY' && pos.netQty > 0) || (leg.side === 'SELL' && pos.netQty < 0)),
      );
      if (match) {
        const actionWord = leg.side === 'BUY' ? 'bought' : 'sold';
        const sign = match.netQty > 0 ? '+' : '';
        warnings.push(
          `${leg.tradingSymbol} is already ${actionWord} and open in your live positions (${sign}${match.netQty} qty / ${match.lots}L).`,
        );
      }
    }
    return Array.from(new Set(warnings));
  };

  const warnIfDuplicates = (candidateLegs: DraftLeg[]) => {
    const warnings = findDuplicateWarnings(candidateLegs);
    if (warnings.length > 0) {
      setDuplicateNotice(warnings);
    }
  };

  const addLeg = () => {
    const atmStrike = activeChain?.atmStrike;
    const defaultInst =
      (atmStrike != null
        ? chainInstruments.find((i) => i.strike === atmStrike && i.optionType === 'CE')
        : undefined) ?? chainInstruments[0];
    const fallbackSym = defaultInst?.tradingSymbol ?? 'NIFTY25500PE';
    const existingQuote = quotesBySymbol[fallbackSym];
    const initialPx = existingQuote?.ltp ?? existingQuote?.bestAsk ?? existingQuote?.bestBid;
    const nextLeg: DraftLeg = {
      id: `leg-${Date.now()}`,
      selected: true,
      tradingSymbol: fallbackSym,
      expiry: defaultInst?.expiry ?? (selectedExpiry || activeChain?.expiry || undefined),
      strike: defaultInst?.strike,
      optionType: defaultInst?.optionType ?? inferOptionTypeFromSymbol(fallbackSym),
      product: 'NRML',
      side: 'BUY',
      lots: 1,
      desiredLimitPrice: initialPx != null && initialPx > 0 ? initialPx.toFixed(2) : '50.00',
      priceLocked: false,
    };
    setLegs((prev) => [...prev, nextLeg]);
    warnIfDuplicates([nextLeg]);
    if (!existingQuote) {
      fetch(`/api/v1/instruments/quotes?symbols=${encodeURIComponent(fallbackSym)}`)
        .then((res) => (res.ok ? res.json() : []))
        .then((items: InstrumentQuote[]) => {
          if (Array.isArray(items) && items.length > 0) {
            const q = items[0];
            setQuotesBySymbol((prev) => ({ ...prev, [q.tradingSymbol]: q }));
            applyQuotePriceForLeg(nextLeg.id, nextLeg.side, q);
          }
        })
        .catch(() => {});
    }
  };

  const removeLeg = (id: string) => {
    setLegs((prev) => prev.filter((l) => l.id !== id));
    if (openPickerLegId === id) {
      setOpenPickerLegId(null);
    }
  };

  const handleToggleSelectAll = () => {
    const allSelected = legs.length > 0 && selectedLegs.length === legs.length;
    setLegs((prev) => prev.map((l) => ({ ...l, selected: !allSelected })));
  };

  const handleToggleLegSelected = (id: string) => {
    setLegs((prev) => prev.map((l) => (l.id === id ? { ...l, selected: !l.selected } : l)));
  };

  const handleClearLegs = () => {
    setLegs([]);
    setOpenPickerLegId(null);
    setPreview(null);
    setPreviewError(null);
  };

  const handleResetPrices = async () => {
    const missingSymbols: string[] = [];
    setLegs((prev) =>
      prev.map((leg) => {
        if (!leg.selected) return leg;
        const q = quotesBySymbol[leg.tradingSymbol];
        const px =
          (q?.ltp != null && q.ltp > 0 ? q.ltp : null) ??
          (leg.side === 'BUY' ? q?.bestAsk : q?.bestBid);
        if (px != null && px > 0) {
          return { ...leg, desiredLimitPrice: px.toFixed(2), priceLocked: false };
        }
        missingSymbols.push(leg.tradingSymbol);
        return { ...leg, priceLocked: false };
      }),
    );
    const uniqueMissing = Array.from(new Set(missingSymbols));
    if (uniqueMissing.length === 0) return;
    try {
      const res = await fetch(
        `/api/v1/instruments/quotes?symbols=${encodeURIComponent(uniqueMissing.join(','))}`,
      );
      if (!res.ok) return;
      const items: InstrumentQuote[] = await res.json();
      if (!Array.isArray(items) || items.length === 0) return;
      const fetchedMap = new Map(items.map((q) => [q.tradingSymbol, q]));
      setQuotesBySymbol((prev) => {
        const next = { ...prev };
        for (const q of items) next[q.tradingSymbol] = q;
        return next;
      });
      setLegs((prev) =>
        prev.map((leg) => {
          if (!leg.selected) return leg;
          const q = fetchedMap.get(leg.tradingSymbol);
          if (!q) return leg;
          const px =
            (q.ltp != null && q.ltp > 0 ? q.ltp : null) ??
            (leg.side === 'BUY' ? q.bestAsk : q.bestBid);
          return px != null && px > 0 ? { ...leg, desiredLimitPrice: px.toFixed(2), priceLocked: false } : leg;
        }),
      );
    } catch {
      // ignore transient errors
    }
  };

  const updateLeg = <K extends keyof DraftLeg>(id: string, key: K, value: DraftLeg[K]) => {
    setLegs((prev) => prev.map((l) => (l.id === id ? { ...l, [key]: value } : l)));
  };

  const handleLegSideToggle = (leg: DraftLeg) => {
    const nextSide: 'BUY' | 'SELL' = leg.side === 'BUY' ? 'SELL' : 'BUY';
    updateLeg(leg.id, 'side', nextSide);
    warnIfDuplicates([{ ...leg, side: nextSide }]);
  };

  const applyQuotePriceForLeg = (
    legId: string,
    side: 'BUY' | 'SELL',
    quote: InstrumentQuote | undefined,
    preferredPrice?: number | null,
    lockPrice = false,
  ) => {
    if (!quote) return;
    const price =
      preferredPrice ??
      (quote.ltp != null && quote.ltp > 0 ? quote.ltp : null) ??
      (side === 'BUY' ? quote.bestAsk : quote.bestBid);
    if (price != null && price > 0) {
      setLegs((prev) =>
        prev.map((l) =>
          l.id === legId
            ? { ...l, desiredLimitPrice: price.toFixed(2), priceLocked: lockPrice }
            : l,
        ),
      );
    }
  };

  const handleLegSymbolChange = async (leg: DraftLeg, nextSymbol: string) => {
    const legChain = getChainForLeg(leg);
    const matched = (legChain?.instruments ?? chainInstruments).find(
      (i) => i.tradingSymbol === nextSymbol,
    );
    setLegs((prev) =>
      prev.map((l) =>
        l.id === leg.id
          ? {
              ...l,
              tradingSymbol: nextSymbol,
              expiry: matched?.expiry ?? l.expiry,
              strike: matched?.strike ?? l.strike,
              optionType: matched?.optionType ?? inferOptionTypeFromSymbol(nextSymbol),
              priceLocked: false,
            }
          : l,
      ),
    );
    warnIfDuplicates([{ ...leg, tradingSymbol: nextSymbol }]);
    const existing = quotesBySymbol[nextSymbol];
    if (existing && existing.ltp != null && existing.ltp > 0) {
      applyQuotePriceForLeg(leg.id, leg.side, existing);
      return;
    }
    try {
      const res = await fetch(`/api/v1/instruments/quotes?symbols=${encodeURIComponent(nextSymbol)}`);
      if (!res.ok) return;
      const items: InstrumentQuote[] = await res.json();
      if (items.length > 0) {
        const q = items[0];
        setQuotesBySymbol((prev) => ({ ...prev, [q.tradingSymbol]: q }));
        applyQuotePriceForLeg(leg.id, leg.side, q);
      }
    } catch {
      // ignore quote lookup errors
    }
  };

  const handleLegExpiryChange = async (leg: DraftLeg, nextExpiry: string) => {
    setSelectedExpiry(nextExpiry);
    setOpenPickerLegId(null);
    updateLeg(leg.id, 'expiry', nextExpiry);
    const targetChain = await ensureChainForExpiry(selectedUnderlying, nextExpiry);
    if (!targetChain || targetChain.instruments.length === 0) return;

    const optType = resolveLegOptionType(leg);
    const anchorStrike = resolveLegStrike(leg) ?? targetChain.atmStrike;
    const sameType = targetChain.instruments.filter((i) => i.optionType === optType);
    const pool = sameType.length > 0 ? sameType : targetChain.instruments;
    let best = pool[0];
    let bestDiff = Math.abs(best.strike - anchorStrike);
    for (const candidate of pool) {
      const diff = Math.abs(candidate.strike - anchorStrike);
      if (diff < bestDiff) {
        best = candidate;
        bestDiff = diff;
      }
    }
    setLegs((prev) =>
      prev.map((l) =>
        l.id === leg.id
          ? {
              ...l,
              tradingSymbol: best.tradingSymbol,
              expiry: best.expiry ?? nextExpiry,
              strike: best.strike,
              optionType: best.optionType,
              priceLocked: false,
            }
          : l,
      ),
    );
    warnIfDuplicates([{ ...leg, tradingSymbol: best.tradingSymbol }]);
    const existing = quotesBySymbol[best.tradingSymbol];
    if (existing && existing.ltp != null && existing.ltp > 0) {
      applyQuotePriceForLeg(leg.id, leg.side, existing);
      return;
    }
    try {
      const res = await fetch(
        `/api/v1/instruments/quotes?symbols=${encodeURIComponent(best.tradingSymbol)}`,
      );
      if (!res.ok) return;
      const items: InstrumentQuote[] = await res.json();
      if (items.length > 0) {
        const q = items[0];
        setQuotesBySymbol((prev) => ({ ...prev, [q.tradingSymbol]: q }));
        applyQuotePriceForLeg(leg.id, leg.side, q);
      }
    } catch {
      // ignore quote lookup errors
    }
  };

  const selectLegInstrument = (leg: DraftLeg, inst: Instrument) => {
    setOpenPickerLegId(null);
    setPickerSearch('');
    void handleLegSymbolChange(leg, inst.tradingSymbol);
  };

  const resolveLegOptionType = (leg: DraftLeg): 'CE' | 'PE' => {
    const legChain = getChainForLeg(leg);
    const matched = (legChain?.instruments ?? chainInstruments).find(
      (i) => i.tradingSymbol === leg.tradingSymbol,
    );
    return matched?.optionType ?? leg.optionType ?? inferOptionTypeFromSymbol(leg.tradingSymbol);
  };

  const resolveLegStrike = (leg: DraftLeg): number | undefined => {
    const legChain = getChainForLeg(leg);
    const matched = (legChain?.instruments ?? chainInstruments).find(
      (i) => i.tradingSymbol === leg.tradingSymbol,
    );
    return matched?.strike ?? leg.strike;
  };

  const stepLegStrike = (leg: DraftLeg, delta: -1 | 1) => {
    const legChain = getChainForLeg(leg);
    const rows = getStrikeRowsForChain(legChain);
    if (rows.length === 0) return;
    const optType = resolveLegOptionType(leg);
    const curStrike = resolveLegStrike(leg) ?? legChain?.atmStrike;
    let idx = rows.findIndex((r) => r.strike === curStrike);
    if (idx < 0 && curStrike != null) {
      idx = rows.reduce(
        (bestIdx, r, i) =>
          Math.abs(r.strike - curStrike) < Math.abs(rows[bestIdx].strike - curStrike) ? i : bestIdx,
        0,
      );
    }
    const nextIdx = Math.max(0, Math.min(rows.length - 1, idx + delta));
    const targetRow = rows[nextIdx];
    const targetInst = optType === 'CE' ? (targetRow?.ce ?? targetRow?.pe) : (targetRow?.pe ?? targetRow?.ce);
    if (targetInst && targetInst.tradingSymbol !== leg.tradingSymbol) {
      void handleLegSymbolChange(leg, targetInst.tradingSymbol);
    }
  };

  const toggleLegOptionType = (leg: DraftLeg, nextType: 'CE' | 'PE') => {
    const curType = resolveLegOptionType(leg);
    if (curType === nextType) return;
    const legChain = getChainForLeg(leg);
    const rows = getStrikeRowsForChain(legChain);
    const curStrike = resolveLegStrike(leg);
    const row =
      rows.find((r) => r.strike === curStrike) ??
      rows.find((r) => r.strike === legChain?.atmStrike) ??
      rows[0];
    const targetInst = nextType === 'CE' ? row?.ce : row?.pe;
    if (targetInst) {
      void handleLegSymbolChange(leg, targetInst.tradingSymbol);
    }
  };

  const handleShiftSelectedStrikes = async (delta: -1 | 1) => {
    if (selectedLegs.length === 0) return;
    const updatedLegs: DraftLeg[] = [];
    const symbolsToFetch: string[] = [];

    setLegs((prev) =>
      prev.map((leg) => {
        if (!leg.selected) return leg;
        const legChain = getChainForLeg(leg);
        const rows = getStrikeRowsForChain(legChain);
        if (rows.length === 0) return leg;
        const optType = resolveLegOptionType(leg);
        const curStrike = resolveLegStrike(leg) ?? legChain?.atmStrike;
        let idx = rows.findIndex((r) => r.strike === curStrike);
        if (idx < 0 && curStrike != null) {
          idx = rows.reduce(
            (bestIdx, r, i) =>
              Math.abs(r.strike - curStrike) < Math.abs(rows[bestIdx].strike - curStrike)
                ? i
                : bestIdx,
            0,
          );
        }
        const nextIdx = Math.max(0, Math.min(rows.length - 1, idx + delta));
        const targetRow = rows[nextIdx];
        const targetInst =
          optType === 'CE' ? (targetRow?.ce ?? targetRow?.pe) : (targetRow?.pe ?? targetRow?.ce);
        if (!targetInst || targetInst.tradingSymbol === leg.tradingSymbol) return leg;

        const q = quotesBySymbol[targetInst.tradingSymbol];
        const px =
          q && q.ltp != null && q.ltp > 0
            ? q.ltp
            : q
              ? leg.side === 'BUY'
                ? q.bestAsk
                : q.bestBid
              : null;
        if (px == null || px <= 0) {
          symbolsToFetch.push(targetInst.tradingSymbol);
        }
        const nextLeg: DraftLeg = {
          ...leg,
          tradingSymbol: targetInst.tradingSymbol,
          expiry: targetInst.expiry ?? leg.expiry,
          strike: targetInst.strike,
          optionType: targetInst.optionType,
          desiredLimitPrice: px != null && px > 0 ? px.toFixed(2) : leg.desiredLimitPrice,
          priceLocked: false,
        };
        updatedLegs.push(nextLeg);
        return nextLeg;
      }),
    );

    if (updatedLegs.length > 0) {
      warnIfDuplicates(updatedLegs);
    }

    const uniqueSymbols = Array.from(new Set(symbolsToFetch));
    if (uniqueSymbols.length === 0) return;
    try {
      const res = await fetch(
        `/api/v1/instruments/quotes?symbols=${encodeURIComponent(uniqueSymbols.join(','))}`,
      );
      if (!res.ok) return;
      const items: InstrumentQuote[] = await res.json();
      if (!Array.isArray(items) || items.length === 0) return;
      const fetchedMap = new Map(items.map((q) => [q.tradingSymbol, q]));
      setQuotesBySymbol((prev) => {
        const next = { ...prev };
        for (const q of items) next[q.tradingSymbol] = q;
        return next;
      });
      setLegs((prev) =>
        prev.map((leg) => {
          if (!leg.selected) return leg;
          const q = fetchedMap.get(leg.tradingSymbol);
          if (!q) return leg;
          const px =
            (q.ltp != null && q.ltp > 0 ? q.ltp : null) ??
            (leg.side === 'BUY' ? q.bestAsk : q.bestBid);
          return px != null && px > 0 ? { ...leg, desiredLimitPrice: px.toFixed(2), priceLocked: false } : leg;
        }),
      );
    } catch {
      // ignore transient errors
    }
  };

  const handleToggleBuilder = () => {
    setBuilderOpen((prev) => {
      const next = !prev;
      if (next) {
        warnIfDuplicates(legs);
      } else {
        setEditingBucketId(null);
      }
      return next;
    });
  };

  const handleCancelEdit = () => {
    setEditingBucketId(null);
    setPreviewError(null);
  };

  const handleStartEditBucket = async (bucket: EntryBucketSnapshot) => {
    const legMap = new Map<
      string,
      {
        legId: string;
        tradingSymbol: string;
        optionType: 'CE' | 'PE';
        product: 'NRML' | 'MIS';
        side: 'BUY' | 'SELL';
        lots: number;
        limitPrice: number;
        useChaser: boolean;
      }
    >();

    for (const wave of bucket.waves) {
      for (const slice of wave.legs) {
        const existing = legMap.get(slice.legId);
        if (existing) {
          existing.lots += slice.lots;
        } else {
          legMap.set(slice.legId, {
            legId: slice.legId,
            tradingSymbol: slice.tradingSymbol,
            optionType: slice.optionType,
            product: slice.product,
            side: slice.side,
            lots: slice.lots,
            limitPrice: slice.limitPrice,
            useChaser: slice.useChaser,
          });
        }
      }
    }

    const groupedLegs = Array.from(legMap.values());
    const symbols = Array.from(new Set(groupedLegs.map((l) => l.tradingSymbol)));
    let metaBySym: Record<string, InstrumentQuote> = {};
    if (symbols.length > 0) {
      try {
        const res = await fetch(
          `/api/v1/instruments/quotes?symbols=${encodeURIComponent(symbols.join(','))}`,
        );
        if (res.ok) {
          const items: InstrumentQuote[] = await res.json();
          if (Array.isArray(items)) {
            metaBySym = Object.fromEntries(items.map((q) => [q.tradingSymbol, q]));
            setQuotesBySymbol((prev) => ({ ...prev, ...metaBySym }));
          }
        }
      } catch {
        // ignore quote lookup errors; fallback to symbol inference
      }
    }

    const firstMeta = groupedLegs.map((l) => metaBySym[l.tradingSymbol]).find((m) => m?.underlying);
    const inferredUnderlying =
      firstMeta?.underlying ??
      underlyings.find((u) => groupedLegs[0]?.tradingSymbol.startsWith(u.underlying))?.underlying ??
      selectedUnderlying;
    const firstExpiry = firstMeta?.expiry ?? selectedExpiry;

    const hydratedLegs: DraftLeg[] = groupedLegs.map((g, idx) => {
      const meta = metaBySym[g.tradingSymbol];
      return {
        id: `edit-${g.legId}-${idx}`,
        selected: true,
        tradingSymbol: g.tradingSymbol,
        expiry: meta?.expiry ?? firstExpiry,
        strike: meta?.strike,
        optionType: meta?.optionType ?? g.optionType,
        product: g.product,
        side: g.side,
        lots: g.lots,
        desiredLimitPrice: Number(g.limitPrice).toFixed(2),
        priceLocked: true,
      };
    });

    setSelectedUnderlying(inferredUnderlying);
    if (firstExpiry) {
      setSelectedExpiry(firstExpiry);
    }
    setChain(null);
    setChainsByExpiry({});
    setOpenPickerLegId(null);
    setLegs(hydratedLegs);
    setSequential(bucket.sequential);
    setBarrierMode(bucket.barrierMode);

    const trig = bucket.triggerState?.trigger;
    if (trig) {
      setTriggerEnabled(true);
      setTriggerUnderlying(trig.underlying);
      setTriggerUnderlyingCustom(true);
      setTriggerCondition(trig.condition);
      if (trig.condition === 'IN_RANGE') {
        setTriggerRangeMin(trig.rangeMin != null ? String(trig.rangeMin) : '');
        setTriggerRangeMax(trig.rangeMax != null ? String(trig.rangeMax) : '');
      } else {
        setTriggerThreshold(trig.thresholdPrice != null ? String(trig.thresholdPrice) : '');
      }
      if (trig.sustainDurationMs >= 60000 && trig.sustainDurationMs % 60000 === 0) {
        setSustainValue(String(trig.sustainDurationMs / 60000));
        setSustainUnit('min');
      } else {
        setSustainValue(String(Math.round(trig.sustainDurationMs / 1000)));
        setSustainUnit('sec');
      }
      setUseChaserOnTrigger(groupedLegs.some((l) => l.useChaser));
    } else {
      setTriggerEnabled(false);
    }

    setPreviewError(null);
    setTriggerFieldError(null);
    setEditingBucketId(bucket.bucketId);
    setBuilderOpen(true);
    window.setTimeout(() => {
      builderRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    }, 0);
  };

  const handleStartEditSlice = (bucketId: string, slice: WaveLegSlice) => {
    if (editingSlice?.waveLegId === slice.waveLegId) {
      setEditingSlice(null);
      return;
    }
    setEditingSlice({
      bucketId,
      waveLegId: slice.waveLegId,
      tradingSymbol: slice.tradingSymbol,
      side: slice.side,
      status: slice.status,
      limitPrice: Number(slice.limitPrice).toFixed(2),
      lots: slice.lots,
      useChaser: slice.useChaser,
      saving: false,
      error: null,
    });
    fetch(`/api/v1/instruments/quotes?symbols=${encodeURIComponent(slice.tradingSymbol)}`)
      .then((res) => (res.ok ? res.json() : []))
      .then((items: InstrumentQuote[]) => {
        if (Array.isArray(items) && items.length > 0) {
          setQuotesBySymbol((prev) => ({ ...prev, [items[0].tradingSymbol]: items[0] }));
        }
      })
      .catch(() => {});
  };

  const handleSaveSliceEdit = async (andRetry = false) => {
    if (!editingSlice) return;
    const parsedPrice = Number(editingSlice.limitPrice);
    if (!Number.isFinite(parsedPrice) || parsedPrice <= 0) {
      setEditingSlice((prev) => (prev ? { ...prev, error: 'Enter limit price > 0' } : null));
      return;
    }
    if (editingSlice.status !== 'CHASING' && (!Number.isFinite(editingSlice.lots) || editingSlice.lots < 1)) {
      setEditingSlice((prev) => (prev ? { ...prev, error: 'Lots must be >= 1' } : null));
      return;
    }

    setEditingSlice((prev) => (prev ? { ...prev, saving: true, error: null } : null));
    try {
      const payload: { limitPrice: number; lots?: number; useChaser?: boolean } = {
        limitPrice: parsedPrice,
      };
      if (editingSlice.status !== 'CHASING') {
        payload.lots = Math.round(editingSlice.lots);
        payload.useChaser = editingSlice.useChaser;
      }
      const res = await fetch(
        `/api/v1/buckets/${encodeURIComponent(editingSlice.bucketId)}/legs/${encodeURIComponent(editingSlice.waveLegId)}`,
        {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(payload),
        },
      );
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      if (andRetry) {
        const retryRes = await fetch(
          `/api/v1/buckets/${encodeURIComponent(editingSlice.bucketId)}/retry-sell`,
          { method: 'POST' },
        );
        if (!retryRes.ok) {
          const body = await retryRes.json().catch(() => ({}));
          throw new Error(body.error || `Retry HTTP ${retryRes.status}`);
        }
      }
      setEditingSlice(null);
      onUpdated();
    } catch (err) {
      setEditingSlice((prev) =>
        prev
          ? {
              ...prev,
              saving: false,
              error: err instanceof Error ? err.message : 'Failed to modify leg',
            }
          : null,
      );
    }
  };

  const seedTriggerPricesFromSpot = (underlyingName: string, force = false) => {
    const q = findIndexQuote(indices, underlyingName);
    if (!q || q.lastPrice <= 0) return;
    const spot = q.lastPrice;
    const step = underlyingName === 'INDIA VIX' ? 0.5 : underlyingName === 'NIFTY' ? 50 : 100;
    if (force || triggerThreshold.trim() === '') {
      setTriggerThreshold(spot.toFixed(2));
    }
    if (force || triggerRangeMin.trim() === '') {
      setTriggerRangeMin(Math.max(0.05, spot - step).toFixed(2));
    }
    if (force || triggerRangeMax.trim() === '') {
      setTriggerRangeMax((spot + step).toFixed(2));
    }
    setTriggerFieldError(null);
  };

  const handleToggleTrigger = (checked: boolean) => {
    setTriggerEnabled(checked);
    setTriggerFieldError(null);
    if (checked) {
      const targetUnderlying = triggerUnderlyingCustom ? triggerUnderlying : selectedUnderlying;
      setTriggerUnderlying(targetUnderlying);
      seedTriggerPricesFromSpot(targetUnderlying, false);
    }
  };

  const handleSubmitBucket = async () => {
    if (selectedLegs.length === 0) return;
    if (triggerEnabled) {
      const err = validateTriggerFields();
      if (err) {
        setTriggerFieldError(err);
        return;
      }
    }
    const priceTrigger = buildPriceTriggerPayload();
    setSubmitting(true);
    setPreviewError(null);
    setTriggerFieldError(null);
    try {
      const endpoint = editingBucketId
        ? `/api/v1/buckets/${encodeURIComponent(editingBucketId)}`
        : '/api/v1/buckets';
      const method = editingBucketId ? 'PUT' : 'POST';
      const res = await fetch(endpoint, {
        method,
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          sequential,
          barrierMode,
          priceTrigger,
          legs: selectedLegs.map((l) => ({
            tradingSymbol: l.tradingSymbol,
            product: l.product,
            side: l.side,
            lots: Number(l.lots),
            desiredLimitPrice: Number(l.desiredLimitPrice),
            useChaser: triggerEnabled && useChaserOnTrigger,
          })),
        }),
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      if (editingBucketId) {
        setEditingBucketId(null);
        setBuilderOpen(false);
      }
      onUpdated();
    } catch (err) {
      setPreviewError(err instanceof Error ? err.message : 'Failed to submit basket');
    } finally {
      setSubmitting(false);
    }
  };

  const handleTriggerNow = async (bucketId: string) => {
    await fetch(`/api/v1/buckets/${encodeURIComponent(bucketId)}/trigger-now`, { method: 'POST' });
    onUpdated();
  };

  const handleChaseLeg = async (bucketId: string, waveLegId: string) => {
    await fetch(
      `/api/v1/buckets/${encodeURIComponent(bucketId)}/legs/${encodeURIComponent(waveLegId)}/chase`,
      { method: 'POST' },
    );
    onUpdated();
  };

  const handleCancelBucket = async (bucketId: string) => {
    setCancellingId(bucketId);
    try {
      await fetch(`/api/v1/buckets/${encodeURIComponent(bucketId)}/cancel`, { method: 'POST' });
      onUpdated();
    } finally {
      setCancellingId((prev) => (prev === bucketId ? null : prev));
    }
  };

  const handleRetrySell = async (bucketId: string) => {
    await fetch(`/api/v1/buckets/${encodeURIComponent(bucketId)}/retry-sell`, { method: 'POST' });
    onUpdated();
  };

  const handleRemoveBucket = async (bucketId: string) => {
    const res = await fetch(`/api/v1/buckets/${encodeURIComponent(bucketId)}`, { method: 'DELETE' });
    if (res.ok) {
      onUpdated();
    }
  };

  const handleClearFinished = async () => {
    await fetch('/api/v1/buckets/finished', { method: 'DELETE' });
    onUpdated();
  };

  const currentInfo = underlyings.find((u) => u.underlying === selectedUnderlying);
  const expiries = activeChain?.availableExpiries ?? currentInfo?.expiries ?? [];
  const strikeStep = activeChain?.strikeStep ?? currentInfo?.strikeStep ?? 50;
  const hasFinishedBuckets = buckets.some((b) => b.status !== 'RUNNING' && b.status !== 'WAITING_TRIGGER');
  const triggerSpotQuote = findIndexQuote(indices, triggerUnderlying);

  const strategyName = useMemo(() => {
    return detectStrategyName(
      selectedLegs.map((l) => ({
        side: l.side,
        optionType: resolveLegOptionType(l),
        strike: resolveLegStrike(l),
        expiry: l.expiry ?? selectedExpiry,
      })),
    );
  }, [selectedLegs, selectedExpiry, chainsByExpiry, activeChain]);

  const basketSummary = useMemo(() => {
    if (selectedLegs.length === 0) {
      return { netUnitPrice: 0, netPremium: 0, hasAllLotSizes: false };
    }
    const validLots = selectedLegs.map((l) => Math.max(1, Math.round(Number(l.lots) || 1)));
    const lotsGcd = validLots.reduce((acc, v) => gcd(acc, v), validLots[0]);

    let netUnitPrice = 0;
    let netPremium = 0;
    let hasAllLotSizes = true;

    for (let i = 0; i < selectedLegs.length; i += 1) {
      const leg = selectedLegs[i];
      const px = Number(leg.desiredLimitPrice) || 0;
      const sign = leg.side === 'SELL' ? 1 : -1;
      const ratioLots = validLots[i] / lotsGcd;
      netUnitPrice += sign * px * ratioLots;

      const legChain = getChainForLeg(leg);
      const inst = (legChain?.instruments ?? chainInstruments).find(
        (c) => c.tradingSymbol === leg.tradingSymbol,
      );
      if (inst && inst.lotSize > 0) {
        netPremium += sign * px * validLots[i] * inst.lotSize;
      } else {
        hasAllLotSizes = false;
      }
    }

    return { netUnitPrice, netPremium, hasAllLotSizes };
  }, [selectedLegs, chainsByExpiry, activeChain, chainInstruments]);

  return (
    <section className="basket-panel" aria-label="Order Basket">
      <div className="basket-header">
        <div className="risk-bar-title-group">
          <h2 className="section-title">Order Basket</h2>
          {buckets.length > 0 && <span className="summary-sub">{buckets.length} active/recent</span>}
        </div>

        <div className="basket-header-actions">
          {hasFinishedBuckets && (
            <button type="button" className="btn" onClick={handleClearFinished}>
              Clear Finished
            </button>
          )}
          <button
            type="button"
            className={`btn ${builderOpen ? '' : 'btn-blue'}`}
            onClick={handleToggleBuilder}
          >
            {builderOpen ? 'Close Basket' : '+ New Basket'}
          </button>
        </div>
      </div>

      {builderOpen && (
        <div className="basket-builder" ref={builderRef}>
          {editingBucketId && (
            <div className="basket-edit-banner" role="status">
              <span>
                Editing <strong>{editingBucketId}</strong> (Waiting for Trigger) — update legs,
                prices, or trigger conditions below.
              </span>
              <button type="button" className="btn btn-sm" onClick={handleCancelEdit}>
                Cancel Edit
              </button>
            </div>
          )}
          <div className="basket-top-bar">
            <div className="basket-top-left">
              <select
                className="basket-select basket-underlying-select"
                aria-label="Underlying Index"
                value={selectedUnderlying}
                onChange={(e) => handleUnderlyingChange(e.target.value)}
              >
                {underlyings.length === 0 ? (
                  <>
                    <option value="NIFTY">NIFTY</option>
                    <option value="BANKNIFTY">BANKNIFTY</option>
                    <option value="SENSEX">SENSEX</option>
                  </>
                ) : (
                  underlyings.map((u) => (
                    <option key={u.underlying} value={u.underlying}>
                      {u.underlying}
                    </option>
                  ))
                )}
              </select>

              <div className="basket-atm-box">
                <span className="basket-field-label">ATM</span>
                <input
                  type="number"
                  className="basket-atm-input num"
                  step={strikeStep}
                  aria-label="ATM Strike"
                  value={atmInput}
                  onChange={(e) => setAtmInput(e.target.value)}
                />
                <span className="basket-atm-meta num">
                  {loadingChain ? 'Loading...' : `±20 (${strikeRows.length})`}
                </span>
              </div>
            </div>

            <div className="basket-top-right">
              <button
                type="button"
                className="basket-link-btn"
                disabled={legs.length === 0}
                onClick={handleClearLegs}
              >
                Clear Legs
              </button>
            </div>
          </div>

          <div className="basket-selection-bar">
            <label className="basket-select-all">
              <input
                ref={selectAllRef}
                type="checkbox"
                checked={legs.length > 0 && selectedLegs.length === legs.length}
                disabled={legs.length === 0}
                onChange={handleToggleSelectAll}
              />
              <span className="basket-selection-text">
                {legs.length === 0
                  ? '0 selected'
                  : selectedLegs.length === legs.length
                    ? `${selectedLegs.length} selected`
                    : `${selectedLegs.length}/${legs.length} selected`}
                {strategyName ? ` – ${strategyName}` : ''}
              </span>
            </label>

            <div className="basket-selection-actions">
              <button
                type="button"
                className="basket-link-btn"
                disabled={selectedLegs.length === 0}
                onClick={handleResetPrices}
              >
                <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                  <path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8" />
                  <path d="M3 3v5h5" />
                  <path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16" />
                  <path d="M16 16h5v5" />
                </svg>
                <span>Reset Prices</span>
              </button>

              <button type="button" className="basket-link-btn" onClick={addLeg}>
                + Add Leg
              </button>
            </div>
          </div>

          <div className="basket-grid">
            <div className="basket-grid-head" aria-hidden="true">
              <span />
              <span>B/S</span>
              <span>Expiry</span>
              <span>Strike</span>
              <span>Type</span>
              <span>Prod</span>
              <span>Lots</span>
              <span>Price</span>
              <span />
            </div>

            {legs.length === 0 ? (
              <div className="basket-empty-rows">
                <span>No legs in basket.</span>
                <button type="button" className="basket-link-btn" onClick={addLeg}>
                  + Add Leg
                </button>
              </div>
            ) : (
              legs.map((leg) => {
                const isBuy = leg.side === 'BUY';
                const legOptType = resolveLegOptionType(leg);
                const legStrike = resolveLegStrike(leg);
                const legChain = getChainForLeg(leg);
                const legStrikeRows = getStrikeRowsForChain(legChain);
                const legExpiry = leg.expiry ?? selectedExpiry;
                const isPickerOpen = openPickerLegId === leg.id;
                const q = quotesBySymbol[leg.tradingSymbol];
                const ltpPx = q?.ltp != null && q.ltp > 0 ? q.ltp : null;
                const bookPx = q ? (isBuy ? q.bestAsk : q.bestBid) : null;
                const showBook = bookPx != null && bookPx > 0 && bookPx !== ltpPx;
                const priceModified =
                  Boolean(leg.priceLocked) &&
                  ltpPx != null &&
                  Math.abs((Number(leg.desiredLimitPrice) || 0) - ltpPx) > 0.009;
                const tooltip = q
                  ? `LTP ${formatPrice(q.ltp)} / Bid ${formatPrice(q.bestBid)} / Ask ${formatPrice(q.bestAsk)} — Click to fill`
                  : 'Sync to live quote';

                return (
                  <div
                    key={leg.id}
                    className={`basket-grid-row ${leg.selected ? '' : 'is-unselected'}`}
                  >
                    <label className="basket-row-check">
                      <input
                        type="checkbox"
                        checked={leg.selected}
                        aria-label={`Select ${leg.tradingSymbol}`}
                        onChange={() => handleToggleLegSelected(leg.id)}
                      />
                    </label>

                    <button
                      type="button"
                      className={`basket-bs-btn ${isBuy ? 'buy' : 'sell'}`}
                      title="Click to toggle Buy / Sell"
                      aria-label={`Toggle side for ${leg.tradingSymbol}, currently ${leg.side}`}
                      onClick={() => handleLegSideToggle(leg)}
                    >
                      {isBuy ? 'B' : 'S'}
                    </button>

                    <select
                      className="basket-select basket-expiry-select"
                      aria-label={`Expiry for ${leg.tradingSymbol}`}
                      value={legExpiry}
                      onChange={(e) => void handleLegExpiryChange(leg, e.target.value)}
                    >
                      {expiries.length === 0 ? (
                        <option value="">Nearest</option>
                      ) : (
                        expiries.map((exp) => (
                          <option key={exp} value={exp} title={formatExpiryOption(exp)}>
                            {formatExpiryShortOption(exp)}
                          </option>
                        ))
                      )}
                    </select>

                    <div
                      className="basket-strike-group"
                      ref={isPickerOpen ? pickerContainerRef : undefined}
                    >
                      <button
                        type="button"
                        className="basket-step-btn"
                        title="Previous strike"
                        aria-label="Step strike down"
                        disabled={
                          legStrikeRows.length === 0 || legStrike === legStrikeRows[0]?.strike
                        }
                        onClick={() => stepLegStrike(leg, -1)}
                      >
                        −
                      </button>
                      <button
                        type="button"
                        className="basket-strike-val num"
                        aria-haspopup="dialog"
                        aria-expanded={isPickerOpen}
                        title={`${leg.tradingSymbol} — Click to open strike chain`}
                        onClick={() => {
                          setPickerSearch('');
                          setOpenPickerLegId((prev) => (prev === leg.id ? null : leg.id));
                        }}
                      >
                        <span>{legStrike != null ? legStrike : leg.tradingSymbol}</span>
                        <span className="strike-caret" aria-hidden="true">▾</span>
                      </button>
                      <button
                        type="button"
                        className="basket-step-btn"
                        title="Next strike"
                        aria-label="Step strike up"
                        disabled={
                          legStrikeRows.length === 0 ||
                          legStrike === legStrikeRows[legStrikeRows.length - 1]?.strike
                        }
                        onClick={() => stepLegStrike(leg, 1)}
                      >
                        +
                      </button>

                      {isPickerOpen && (
                        <div
                          className="strike-popover"
                          role="dialog"
                          aria-label={`Select ${selectedUnderlying} strike`}
                        >
                          <div className="strike-popover-head">
                            <input
                              ref={pickerSearchInputRef}
                              type="text"
                              inputMode="numeric"
                              className="strike-search-input num"
                              placeholder="Filter strike..."
                              aria-label="Filter strikes"
                              value={pickerSearch}
                              onChange={(e) => setPickerSearch(e.target.value)}
                            />
                          </div>
                          <div className="strike-chain-header">
                            <span>CE</span>
                            <span>Strike</span>
                            <span>PE</span>
                          </div>
                          <div className="strike-chain-list">
                            {filteredStrikeRows.length === 0 ? (
                              <div className="strike-chain-empty">No matching strikes</div>
                            ) : (
                              filteredStrikeRows.map((row) => {
                                const isAtm = row.strike === openPickerChain?.atmStrike;
                                const isCurrentStrike = row.strike === legStrike;
                                const ceActive = row.ce?.tradingSymbol === leg.tradingSymbol;
                                const peActive = row.pe?.tradingSymbol === leg.tradingSymbol;
                                const centerInst =
                                  legOptType === 'CE' ? (row.ce ?? row.pe) : (row.pe ?? row.ce);
                                return (
                                  <div
                                    key={row.strike}
                                    ref={
                                      isCurrentStrike || (!legStrike && isAtm)
                                        ? activeStrikeRowRef
                                        : undefined
                                    }
                                    className={`strike-chain-row ${isAtm ? 'strike-atm-row' : ''}`}
                                  >
                                    <button
                                      type="button"
                                      className={`strike-opt-btn ce ${ceActive ? 'active' : ''}`}
                                      disabled={!row.ce}
                                      onClick={() => row.ce && selectLegInstrument(leg, row.ce)}
                                    >
                                      CE
                                    </button>
                                    <button
                                      type="button"
                                      className={`strike-val-btn num ${isCurrentStrike ? 'active' : ''}`}
                                      disabled={!centerInst}
                                      onClick={() =>
                                        centerInst && selectLegInstrument(leg, centerInst)
                                      }
                                    >
                                      <span>{row.strike}</span>
                                      {isAtm && <span className="strike-atm-badge">ATM</span>}
                                    </button>
                                    <button
                                      type="button"
                                      className={`strike-opt-btn pe ${peActive ? 'active' : ''}`}
                                      disabled={!row.pe}
                                      onClick={() => row.pe && selectLegInstrument(leg, row.pe)}
                                    >
                                      PE
                                    </button>
                                  </div>
                                );
                              })
                            )}
                          </div>
                        </div>
                      )}
                    </div>

                    <button
                      type="button"
                      className={`basket-type-btn ${legOptType.toLowerCase()}`}
                      title="Click to toggle CE / PE"
                      aria-label={`Option type ${legOptType}, click to toggle`}
                      onClick={() => toggleLegOptionType(leg, legOptType === 'CE' ? 'PE' : 'CE')}
                    >
                      {legOptType}
                    </button>

                    <button
                      type="button"
                      className={`basket-prod-btn ${leg.product}`}
                      title="Click to toggle NRML / MIS"
                      aria-label={`Product ${leg.product}, click to toggle`}
                      onClick={() =>
                        updateLeg(leg.id, 'product', leg.product === 'NRML' ? 'MIS' : 'NRML')
                      }
                    >
                      {leg.product}
                    </button>

                    <div className="basket-lots-group">
                      <button
                        type="button"
                        className="basket-step-btn"
                        aria-label="Decrease lots"
                        disabled={leg.lots <= 1}
                        onClick={() => updateLeg(leg.id, 'lots', Math.max(1, (Number(leg.lots) || 1) - 1))}
                      >
                        −
                      </button>
                      <input
                        type="number"
                        min={1}
                        className="basket-lots-input num"
                        aria-label="Lots"
                        value={leg.lots}
                        onChange={(e) => updateLeg(leg.id, 'lots', Math.max(1, Number(e.target.value) || 1))}
                      />
                      <button
                        type="button"
                        className="basket-step-btn"
                        aria-label="Increase lots"
                        onClick={() => updateLeg(leg.id, 'lots', (Number(leg.lots) || 1) + 1)}
                      >
                        +
                      </button>
                    </div>

                    <div className="basket-price-cell">
                      <div className="basket-price-input-wrap">
                        <input
                          type="number"
                          step="0.05"
                          min="0.05"
                          className="basket-price-input num"
                          aria-label="Limit Price"
                          value={leg.desiredLimitPrice}
                          onFocus={() => {
                            focusedPriceLegIdRef.current = leg.id;
                          }}
                          onBlur={() => {
                            if (focusedPriceLegIdRef.current === leg.id) {
                              focusedPriceLegIdRef.current = null;
                            }
                          }}
                          onChange={(e) => {
                            const val = e.target.value;
                            setLegs((prev) =>
                              prev.map((l) =>
                                l.id === leg.id
                                  ? { ...l, desiredLimitPrice: val, priceLocked: true }
                                  : l,
                              ),
                            );
                          }}
                        />
                        {priceModified && (
                          <span
                            className="basket-price-dot"
                            title={`Custom limit (live LTP ${formatPrice(ltpPx)})`}
                            aria-hidden="true"
                          />
                        )}
                      </div>
                      {(ltpPx != null || showBook) && (
                        <div className="basket-micro-quotes">
                          {ltpPx != null && (
                            <button
                              type="button"
                              className="basket-micro-quote num"
                              title={tooltip}
                              onClick={() => applyQuotePriceForLeg(leg.id, leg.side, q, ltpPx, false)}
                            >
                              LTP {ltpPx.toFixed(1)}
                            </button>
                          )}
                          {showBook && (
                            <button
                              type="button"
                              className="basket-micro-quote num"
                              title={tooltip}
                              onClick={() => applyQuotePriceForLeg(leg.id, leg.side, q, bookPx, true)}
                            >
                              {isBuy ? 'Ask' : 'Bid'} {bookPx.toFixed(1)}
                            </button>
                          )}
                        </div>
                      )}
                    </div>

                    <div className="basket-row-actions">
                      <button
                        type="button"
                        className="basket-icon-btn"
                        title={tooltip}
                        aria-label={`Sync price for ${leg.tradingSymbol}`}
                        disabled={!q || (ltpPx == null && bookPx == null)}
                        onClick={() => applyQuotePriceForLeg(leg.id, leg.side, q, ltpPx ?? bookPx, false)}
                      >
                        <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                          <path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8" />
                          <path d="M3 3v5h5" />
                          <path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16" />
                          <path d="M16 16h5v5" />
                        </svg>
                      </button>

                      <button
                        type="button"
                        className="basket-icon-btn danger"
                        title="Remove leg"
                        aria-label={`Remove ${leg.tradingSymbol}`}
                        onClick={() => removeLeg(leg.id)}
                      >
                        <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                          <path d="M3 6h18" />
                          <path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6" />
                          <path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2" />
                          <line x1="10" y1="11" x2="10" y2="17" />
                          <line x1="14" y1="11" x2="14" y2="17" />
                        </svg>
                      </button>
                    </div>
                  </div>
                );
              })
            )}
          </div>

          <div className="basket-utility-bar">
            <div className="basket-util-group">
              <span className="basket-field-label">Shift</span>
              <div className="basket-shift-group">
                <button
                  type="button"
                  className="basket-step-btn"
                  title="Shift selected strikes down"
                  aria-label="Shift selected strikes down"
                  disabled={selectedLegs.length === 0 || strikeRows.length === 0}
                  onClick={() => void handleShiftSelectedStrikes(-1)}
                >
                  −
                </button>
                <span className="basket-shift-val num">{strikeStep}</span>
                <button
                  type="button"
                  className="basket-step-btn"
                  title="Shift selected strikes up"
                  aria-label="Shift selected strikes up"
                  disabled={selectedLegs.length === 0 || strikeRows.length === 0}
                  onClick={() => void handleShiftSelectedStrikes(1)}
                >
                  +
                </button>
              </div>
            </div>

            <span className="basket-util-divider" aria-hidden="true" />

            <div className="basket-util-group">
              <label className="one-click-toggle">
                <input
                  type="checkbox"
                  checked={sequential}
                  onChange={(e) => setSequential(e.target.checked)}
                />
                <span>Hedged Sequence (Buys → Sells)</span>
              </label>

              {sequential && (
                <select
                  className="basket-select"
                  aria-label="Bucket Barrier Mode"
                  value={barrierMode}
                  onChange={(e) => setBarrierMode(e.target.value as BucketBarrierMode)}
                >
                  <option value="BUCKET_BARRIER">All Buys → All Sells</option>
                  <option value="PAIRED_BY_OPTION_TYPE">Pair CE / PE</option>
                </select>
              )}
            </div>

            <span className="basket-util-divider" aria-hidden="true" />

            <div className="basket-util-group">
              <label className="one-click-toggle">
                <input
                  type="checkbox"
                  checked={triggerEnabled}
                  onChange={(e) => handleToggleTrigger(e.target.checked)}
                />
                <span>Price Trigger</span>
              </label>
            </div>
          </div>

          {previewError && (
            <div className="kite-banner danger" role="alert">
              {previewError}
            </div>
          )}

          {triggerEnabled && (
            <div className="basket-trigger-bar" aria-label="Underlying Price Trigger Settings">
              <div className="basket-trigger-field">
                <label className="summary-sub" htmlFor={triggerUnderlyingId}>
                  Index
                </label>
                <select
                  id={triggerUnderlyingId}
                  className="exit-seq-select"
                  value={triggerUnderlying}
                  onChange={(e) => {
                    const next = e.target.value;
                    setTriggerUnderlying(next);
                    setTriggerUnderlyingCustom(true);
                    setTriggerFieldError(null);
                    seedTriggerPricesFromSpot(next, true);
                  }}
                >
                  {TRIGGER_UNDERLYINGS.map((u) => (
                    <option key={u} value={u}>
                      {u}
                    </option>
                  ))}
                </select>
                {triggerSpotQuote && (
                  <button
                    type="button"
                    className="quote-fill-btn num"
                    title="Click to fill from current spot price"
                    onClick={() => seedTriggerPricesFromSpot(triggerUnderlying, true)}
                  >
                    Spot {formatPrice(triggerSpotQuote.lastPrice)}
                  </button>
                )}
              </div>

              <div className="basket-trigger-field">
                <label className="summary-sub" htmlFor={triggerConditionId}>
                  Condition
                </label>
                <select
                  id={triggerConditionId}
                  className="exit-seq-select"
                  value={triggerCondition}
                  onChange={(e) => {
                    setTriggerCondition(e.target.value as TriggerConditionType);
                    setTriggerFieldError(null);
                  }}
                >
                  <option value="ABOVE_OR_EQUAL">At or Above (≥)</option>
                  <option value="BELOW_OR_EQUAL">At or Below (≤)</option>
                  <option value="IN_RANGE">Within Range</option>
                </select>
              </div>

              {triggerCondition === 'IN_RANGE' ? (
                <>
                  <div className="basket-trigger-field">
                    <label className="summary-sub" htmlFor={triggerMinId}>
                      Min
                    </label>
                    <input
                      id={triggerMinId}
                      type="number"
                      step="0.05"
                      min="0.05"
                      className="basket-num-input num"
                      style={{ width: 96 }}
                      aria-invalid={triggerFieldError !== null}
                      aria-describedby={triggerFieldError ? triggerErrorId : undefined}
                      value={triggerRangeMin}
                      onChange={(e) => {
                        setTriggerRangeMin(e.target.value);
                        setTriggerFieldError(null);
                      }}
                      onBlur={() => setTriggerFieldError(validateTriggerFields())}
                    />
                  </div>
                  <div className="basket-trigger-field">
                    <label className="summary-sub" htmlFor={triggerMaxId}>
                      Max
                    </label>
                    <input
                      id={triggerMaxId}
                      type="number"
                      step="0.05"
                      min="0.05"
                      className="basket-num-input num"
                      style={{ width: 96 }}
                      aria-invalid={triggerFieldError !== null}
                      aria-describedby={triggerFieldError ? triggerErrorId : undefined}
                      value={triggerRangeMax}
                      onChange={(e) => {
                        setTriggerRangeMax(e.target.value);
                        setTriggerFieldError(null);
                      }}
                      onBlur={() => setTriggerFieldError(validateTriggerFields())}
                    />
                  </div>
                </>
              ) : (
                <div className="basket-trigger-field">
                  <label className="summary-sub" htmlFor={triggerTargetId}>
                    Target
                  </label>
                  <input
                    id={triggerTargetId}
                    type="number"
                    step="0.05"
                    min="0.05"
                    className="basket-num-input num"
                    style={{ width: 100 }}
                    aria-invalid={triggerFieldError !== null}
                    aria-describedby={triggerFieldError ? triggerErrorId : undefined}
                    value={triggerThreshold}
                    onChange={(e) => {
                      setTriggerThreshold(e.target.value);
                      setTriggerFieldError(null);
                    }}
                    onBlur={() => setTriggerFieldError(validateTriggerFields())}
                  />
                </div>
              )}

              <div className="basket-trigger-field basket-trigger-sustain">
                <label className="summary-sub" htmlFor={triggerSustainId}>
                  Sustain
                </label>
                <input
                  id={triggerSustainId}
                  type="number"
                  min={0}
                  step={1}
                  className="basket-num-input num"
                  style={{ width: 64 }}
                  aria-invalid={triggerFieldError !== null}
                  aria-describedby={triggerFieldError ? triggerErrorId : undefined}
                  value={sustainValue}
                  onChange={(e) => {
                    setSustainValue(e.target.value);
                    setTriggerFieldError(null);
                  }}
                  onBlur={() => setTriggerFieldError(validateTriggerFields())}
                />
                <select
                  id={triggerUnitId}
                  className="exit-seq-select"
                  aria-label="Sustain Duration Unit"
                  value={sustainUnit}
                  onChange={(e) => setSustainUnit(e.target.value as 'sec' | 'min')}
                >
                  <option value="sec">sec</option>
                  <option value="min">min</option>
                </select>
              </div>

              <label
                className="one-click-toggle"
                title="When triggered, automatically chase limit prices using Smart Limit Chaser instead of resting at fixed limit prices."
              >
                <input
                  type="checkbox"
                  checked={useChaserOnTrigger}
                  onChange={(e) => setUseChaserOnTrigger(e.target.checked)}
                />
                <span>Use Smart Chaser on Trigger</span>
              </label>

              {triggerFieldError && (
                <div id={triggerErrorId} className="basket-trigger-error" role="alert">
                  {triggerFieldError}
                </div>
              )}
            </div>
          )}

          <div className="basket-footer-v2">
            <div className="basket-footer-meta">
              {preview && (
                <span className="wave-preview-pill">
                  {previewLoading ? 'Updating waves...' : preview.summary}
                </span>
              )}
            </div>

            <div className="basket-footer-right">
              {selectedLegs.length > 0 && (
                <div className="basket-summary-metrics">
                  <span className="basket-metric">
                    <span className="basket-metric-label">Price</span>
                    <strong className="num">
                      {basketSummary.netUnitPrice >= 0 ? 'Get' : 'Pay'}{' '}
                      ₹{Math.abs(basketSummary.netUnitPrice).toFixed(2)}
                    </strong>
                  </span>
                  {basketSummary.hasAllLotSizes && (
                    <span className="basket-metric">
                      <span className="basket-metric-label">Premium</span>
                      <strong className="num">
                        {basketSummary.netPremium >= 0 ? 'Get' : 'Pay'}{' '}
                        ₹{Math.round(Math.abs(basketSummary.netPremium)).toLocaleString('en-IN')}
                      </strong>
                    </span>
                  )}
                </div>
              )}

              {editingBucketId && (
                <button
                  type="button"
                  className="btn"
                  disabled={submitting}
                  onClick={handleCancelEdit}
                >
                  Cancel Edit
                </button>
              )}

              <button
                type="button"
                className="btn btn-blue basket-cta-btn"
                disabled={
                  submitting ||
                  selectedLegs.length === 0 ||
                  selectedLegs.some((l) => l.lots <= 0 || Number(l.desiredLimitPrice) <= 0)
                }
                onClick={handleSubmitBucket}
              >
                {editingBucketId
                  ? submitting
                    ? 'Updating...'
                    : triggerEnabled
                      ? `Update Basket (${selectedLegs.length})`
                      : `Update & Execute (${selectedLegs.length})`
                  : triggerEnabled
                    ? submitting
                      ? 'Arming...'
                      : `Arm Basket (${selectedLegs.length})`
                    : submitting
                      ? 'Placing...'
                      : `Place Basket (${selectedLegs.length})`}
              </button>
            </div>
          </div>
        </div>
      )}

      {buckets.length > 0 && (
        <div className="bucket-monitor-list">
          {buckets.map((bucket) => {
            const isHalted =
              bucket.status === 'HALTED_NEEDS_ATTENTION' || bucket.status === 'RECOVERY_PAUSED';
            const isWaiting = bucket.status === 'WAITING_TRIGGER';
            const isRunning = bucket.status === 'RUNNING';
            const trig = bucket.triggerState;
            return (
              <div
                key={bucket.bucketId}
                className={`bucket-card ${bucket.legInAlert ? 'leg-in-alert' : ''}`}
              >
                <div className="bucket-card-head">
                  <div>
                    <strong>{bucket.bucketId}</strong>
                    <span className="exch-tag">{bucket.summary}</span>
                  </div>

                  <div className="bucket-card-actions">
                    <span
                      className={`status-tag ${
                        isHalted
                          ? 'danger'
                          : bucket.status === 'COMPLETED'
                            ? 'ok'
                            : isWaiting
                              ? 'info'
                              : 'warn'
                      }`}
                    >
                      {isWaiting ? 'WAITING TRIGGER' : bucket.status}
                    </span>
                    {isWaiting && (
                      <>
                        <button
                          type="button"
                          className="btn"
                          onClick={() => void handleStartEditBucket(bucket)}
                        >
                          Modify
                        </button>
                        <button
                          type="button"
                          className="btn btn-blue"
                          onClick={() => handleTriggerNow(bucket.bucketId)}
                        >
                          Execute Now
                        </button>
                      </>
                    )}
                    {isHalted && (
                      <button
                        type="button"
                        className="btn btn-orange"
                        onClick={() => handleRetrySell(bucket.bucketId)}
                      >
                        Retry Sell
                      </button>
                    )}
                    {(isRunning || isWaiting || isHalted) && (
                      <button
                        type="button"
                        className="btn"
                        disabled={cancellingId === bucket.bucketId}
                        onClick={() => handleCancelBucket(bucket.bucketId)}
                      >
                        {cancellingId === bucket.bucketId ? 'Cancelling...' : 'Cancel'}
                      </button>
                    )}
                    {!isRunning && !isWaiting && (
                      <button
                        type="button"
                        className="basket-remove-btn"
                        title="Remove from list"
                        aria-label={`Remove ${bucket.bucketId}`}
                        onClick={() => handleRemoveBucket(bucket.bucketId)}
                      >
                        ×
                      </button>
                    )}
                  </div>
                </div>

                {trig && (
                  <div className="bucket-trigger-banner">
                    <div className="bucket-trigger-meta">
                      <strong>{formatTriggerRule(trig.trigger)}</strong>
                      {trig.lastObservedPrice != null && (
                        <span className="summary-sub num">
                          Live: {formatPrice(trig.lastObservedPrice)}
                        </span>
                      )}
                      <span className="summary-sub num">{trig.statusNote}</span>
                    </div>
                    {isWaiting && trig.conditionMet && trig.trigger.sustainDurationMs > 0 && (
                      <progress
                        className="bucket-trigger-progress"
                        value={Math.min(trig.sustainedMs, trig.trigger.sustainDurationMs)}
                        max={trig.trigger.sustainDurationMs}
                        aria-label="Condition sustain progress"
                      />
                    )}
                  </div>
                )}

                {bucket.legInAlert && (
                  <div className="kite-banner warn" role="status">
                    Leg-In Alert: Buy filled while Sell leg is resting or requires attention.
                  </div>
                )}

                <div className="bucket-waves-grid">
                  {bucket.waves.map((wave) => (
                    <div key={wave.waveId} className="wave-card">
                      <div className="wave-card-head">
                        <span>
                          Wave {wave.waveIndex}/{bucket.waves.length}
                        </span>
                        <span
                          className={`status-tag ${
                            wave.status === 'HALTED_NEEDS_ATTENTION'
                              ? 'danger'
                              : wave.status === 'COMPLETED'
                                ? 'ok'
                                : 'warn'
                          }`}
                        >
                          {wave.status}
                        </span>
                      </div>

                      {wave.legs.map((slice) => {
                        const bucketEditable =
                          bucket.status !== 'COMPLETED' && bucket.status !== 'CANCELLED';
                        const sliceModifiable =
                          bucketEditable &&
                          (slice.status === 'PENDING' ||
                            slice.status === 'SUBMITTED' ||
                            slice.status === 'REJECTED' ||
                            slice.status === 'CHASING');
                        const isEditingThisSlice = editingSlice?.waveLegId === slice.waveLegId;
                        const sliceQuote = quotesBySymbol[slice.tradingSymbol];
                        const sliceLtp =
                          sliceQuote?.ltp != null && sliceQuote.ltp > 0 ? sliceQuote.ltp : null;
                        const sliceBook = sliceQuote
                          ? slice.side === 'BUY'
                            ? sliceQuote.bestAsk
                            : sliceQuote.bestBid
                          : null;

                        return (
                          <div key={slice.waveLegId}>
                            <div className="wave-slice-row">
                              <div className="chaser-main">
                                <span className={slice.side === 'BUY' ? 'buy-qty' : 'sell-qty'}>
                                  {slice.side}
                                </span>
                                <span className="chaser-symbol">{slice.tradingSymbol}</span>
                                <span className="num">
                                  {slice.lots}L ({slice.filledQty}/{slice.quantity})
                                </span>
                                <span className="num">@ {formatPrice(slice.limitPrice)}</span>
                                {sliceLtp != null && (
                                  <span className="wave-slice-ltp num">
                                    LTP {formatPrice(sliceLtp)}
                                  </span>
                                )}
                                {slice.useChaser && <span className="status-tag info">CHASER</span>}
                                {slice.retryCount > 0 && (
                                  <span className="status-tag warn">Retry {slice.retryCount}/3</span>
                                )}
                              </div>

                              <div className="chaser-right">
                                <span
                                  className={`status-tag ${
                                    slice.status === 'REJECTED'
                                      ? 'danger'
                                      : slice.status === 'FILLED'
                                        ? 'ok'
                                        : 'warn'
                                  }`}
                                >
                                  {slice.status}
                                </span>
                                {sliceModifiable && (
                                  <button
                                    type="button"
                                    className="btn btn-sm"
                                    onClick={() => handleStartEditSlice(bucket.bucketId, slice)}
                                  >
                                    {isEditingThisSlice ? 'Close' : 'Modify'}
                                  </button>
                                )}
                                {slice.status === 'SUBMITTED' && (
                                  <button
                                    type="button"
                                    className="btn btn-sm btn-orange"
                                    onClick={() => handleChaseLeg(bucket.bucketId, slice.waveLegId)}
                                  >
                                    Chase Now
                                  </button>
                                )}
                              </div>
                            </div>

                            {isEditingThisSlice && editingSlice && (
                              <div className="wave-slice-editor" aria-label={`Modify ${slice.tradingSymbol}`}>
                                <div className="wave-slice-editor-fields">
                                  <label className="basket-num-group">
                                    <span className="summary-sub">Limit ₹</span>
                                    <input
                                      type="number"
                                      step="0.05"
                                      min="0.05"
                                      className="basket-num-input num"
                                      style={{ width: 88 }}
                                      value={editingSlice.limitPrice}
                                      onChange={(e) =>
                                        setEditingSlice((prev) =>
                                          prev
                                            ? { ...prev, limitPrice: e.target.value, error: null }
                                            : null,
                                        )
                                      }
                                    />
                                  </label>

                                  {sliceLtp != null && (
                                    <button
                                      type="button"
                                      className="basket-micro-quote num"
                                      onClick={() =>
                                        setEditingSlice((prev) =>
                                          prev
                                            ? { ...prev, limitPrice: sliceLtp.toFixed(2), error: null }
                                            : null,
                                        )
                                      }
                                    >
                                      LTP {sliceLtp.toFixed(2)}
                                    </button>
                                  )}
                                  {sliceBook != null && sliceBook > 0 && sliceBook !== sliceLtp && (
                                    <button
                                      type="button"
                                      className="basket-micro-quote num"
                                      onClick={() =>
                                        setEditingSlice((prev) =>
                                          prev
                                            ? { ...prev, limitPrice: sliceBook.toFixed(2), error: null }
                                            : null,
                                        )
                                      }
                                    >
                                      {slice.side === 'BUY' ? 'Ask' : 'Bid'} {sliceBook.toFixed(2)}
                                    </button>
                                  )}

                                  <label className="basket-num-group">
                                    <span className="summary-sub">Lots</span>
                                    <input
                                      type="number"
                                      min={1}
                                      disabled={editingSlice.status === 'CHASING'}
                                      title={
                                        editingSlice.status === 'CHASING'
                                          ? 'Lots cannot be changed while Smart Chaser is active'
                                          : undefined
                                      }
                                      className="basket-num-input num"
                                      style={{ width: 64 }}
                                      value={editingSlice.lots}
                                      onChange={(e) =>
                                        setEditingSlice((prev) =>
                                          prev
                                            ? {
                                                ...prev,
                                                lots: Math.max(1, Number(e.target.value) || 1),
                                                error: null,
                                              }
                                            : null,
                                        )
                                      }
                                    />
                                  </label>

                                  {editingSlice.status !== 'CHASING' && (
                                    <label className="one-click-toggle">
                                      <input
                                        type="checkbox"
                                        checked={editingSlice.useChaser}
                                        onChange={(e) =>
                                          setEditingSlice((prev) =>
                                            prev ? { ...prev, useChaser: e.target.checked } : null,
                                          )
                                        }
                                      />
                                      <span>Use Chaser</span>
                                    </label>
                                  )}
                                </div>

                                <div className="wave-slice-editor-actions">
                                  <button
                                    type="button"
                                    className="btn btn-sm btn-blue"
                                    disabled={editingSlice.saving}
                                    onClick={() => void handleSaveSliceEdit(false)}
                                  >
                                    {editingSlice.saving ? 'Saving...' : 'Save'}
                                  </button>
                                  {editingSlice.status === 'REJECTED' && (
                                    <button
                                      type="button"
                                      className="btn btn-sm btn-orange"
                                      disabled={editingSlice.saving}
                                      onClick={() => void handleSaveSliceEdit(true)}
                                    >
                                      Save &amp; Retry
                                    </button>
                                  )}
                                  <button
                                    type="button"
                                    className="btn btn-sm"
                                    disabled={editingSlice.saving}
                                    onClick={() => setEditingSlice(null)}
                                  >
                                    Cancel
                                  </button>
                                </div>

                                {editingSlice.error && (
                                  <div className="wave-slice-editor-error" role="alert">
                                    {editingSlice.error}
                                  </div>
                                )}
                              </div>
                            )}
                          </div>
                        );
                      })}
                    </div>
                  ))}
                </div>
              </div>
            );
          })}
        </div>
      )}

      <dialog
        ref={dupDialogRef}
        aria-labelledby="duplicate-trade-title"
        onClose={() => setDuplicateNotice(null)}
      >
        <div className="kite-dialog-header orange">
          <h1 id="duplicate-trade-title">Duplicate Trade Notice</h1>
          <button
            type="button"
            className="kite-dialog-close"
            onClick={() => setDuplicateNotice(null)}
            aria-label="Close"
          >
            ×
          </button>
        </div>

        <div className="kite-dialog-body">
          <div className="kite-banner warn" role="status">
            <div>
              <strong>Same strike &amp; side already open in live positions:</strong>
              <ul style={{ margin: '6px 0 0 18px', padding: 0 }}>
                {(duplicateNotice ?? []).map((msg) => (
                  <li key={msg}>{msg}</li>
                ))}
              </ul>
            </div>
          </div>
          <div className="summary-sub">
            No automatic action has been taken. You may keep or adjust this leg before placing your basket.
          </div>
        </div>

        <div className="kite-dialog-footer">
          <button
            type="button"
            className="btn btn-orange"
            autoFocus
            onClick={() => setDuplicateNotice(null)}
          >
            OK
          </button>
        </div>
      </dialog>
    </section>
  );
});
