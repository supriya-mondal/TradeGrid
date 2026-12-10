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
  ManagedPosition,
  TriggerConditionType,
  UnderlyingInfo,
} from '../types';

interface EntryBucketPanelProps {
  buckets: EntryBucketSnapshot[];
  openPositions: ManagedPosition[];
  indices?: IndexQuote[];
  kiteConnected?: boolean;
  liveMarketClosed?: boolean;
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
  tradingSymbol: string;
  strike?: number;
  optionType?: 'CE' | 'PE';
  product: 'NRML' | 'MIS';
  side: 'BUY' | 'SELL';
  lots: number;
  desiredLimitPrice: string;
}

const DEFAULT_LEGS: DraftLeg[] = [
  {
    id: 'leg-1',
    tradingSymbol: 'NIFTY27000CE',
    strike: 27000,
    optionType: 'CE',
    product: 'NRML',
    side: 'BUY',
    lots: 1,
    desiredLimitPrice: '43.00',
  },
  {
    id: 'leg-2',
    tradingSymbol: 'NIFTY26000CE',
    strike: 26000,
    optionType: 'CE',
    product: 'NRML',
    side: 'SELL',
    lots: 1,
    desiredLimitPrice: '128.00',
  },
];

export const EntryBucketPanel = memo(function EntryBucketPanel({
  buckets,
  openPositions,
  indices,
  kiteConnected = false,
  liveMarketClosed = false,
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

  const pickerContainerRef = useRef<HTMLDivElement>(null);
  const pickerSearchInputRef = useRef<HTMLInputElement>(null);
  const activeStrikeRowRef = useRef<HTMLDivElement>(null);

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
        if (data.expiry && (!selectedExpiry || !data.availableExpiries.includes(selectedExpiry))) {
          setSelectedExpiry(data.expiry);
        }
        const bySymbol = new Map(data.instruments.map((i) => [i.tradingSymbol, i]));
        setLegs((prev) =>
          prev.map((leg, idx) => {
            const exact = bySymbol.get(leg.tradingSymbol);
            if (exact) {
              return { ...leg, strike: exact.strike, optionType: exact.optionType };
            }
            if (data.instruments.length === 0) {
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

  const legSymbolsKey = Array.from(new Set(legs.map((l) => l.tradingSymbol))).join(',');

  useEffect(() => {
    if (!builderOpen || !legSymbolsKey) return;
    let disposed = false;

    const loadQuotes = () => {
      fetch(`/api/v1/instruments/quotes?symbols=${encodeURIComponent(legSymbolsKey)}`)
        .then((res) => (res.ok ? res.json() : []))
        .then((items: InstrumentQuote[]) => {
          if (disposed || !Array.isArray(items)) return;
          setQuotesBySymbol((prev) => {
            const next = { ...prev };
            for (const q of items) {
              next[q.tradingSymbol] = q;
            }
            return next;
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
  }, [builderOpen, legSymbolsKey, liveMarketClosed]);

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

  useEffect(() => {
    if (!builderOpen || legs.length === 0) return;
    const valid = legs.every((l) => l.lots > 0 && Number(l.desiredLimitPrice) > 0);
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
      fetch('/api/v1/buckets/preview', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        signal: controller.signal,
        body: JSON.stringify({
          sequential,
          barrierMode,
          priceTrigger,
          legs: legs.map((l) => ({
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
    legs,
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

  const strikeRows = useMemo<StrikeRow[]>(() => {
    const map = new Map<number, StrikeRow>();
    for (const inst of chainInstruments) {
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
  }, [chainInstruments]);

  const filteredStrikeRows = useMemo(() => {
    const q = pickerSearch.trim();
    if (!q) return strikeRows;
    return strikeRows.filter((r) => String(r.strike).includes(q));
  }, [strikeRows, pickerSearch]);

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
    const atmStrike = chain?.atmStrike;
    const defaultInst =
      (atmStrike != null
        ? chainInstruments.find((i) => i.strike === atmStrike && i.optionType === 'CE')
        : undefined) ?? chainInstruments[0];
    const fallbackSym = defaultInst?.tradingSymbol ?? 'NIFTY25500PE';
    const existingQuote = quotesBySymbol[fallbackSym];
    const initialPx = existingQuote?.ltp ?? existingQuote?.bestAsk ?? existingQuote?.bestBid;
    const nextLeg: DraftLeg = {
      id: `leg-${Date.now()}`,
      tradingSymbol: fallbackSym,
      product: 'NRML',
      side: 'BUY',
      lots: 1,
      desiredLimitPrice: initialPx != null && initialPx > 0 ? initialPx.toFixed(2) : '50.00',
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
    setLegs((prev) => (prev.length > 1 ? prev.filter((l) => l.id !== id) : prev));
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
  ) => {
    if (!quote) return;
    const price =
      preferredPrice ??
      (quote.ltp != null && quote.ltp > 0 ? quote.ltp : null) ??
      (side === 'BUY' ? quote.bestAsk : quote.bestBid);
    if (price != null && price > 0) {
      updateLeg(legId, 'desiredLimitPrice', price.toFixed(2));
    }
  };

  const handleLegSymbolChange = async (leg: DraftLeg, nextSymbol: string) => {
    const matched = chainInstruments.find((i) => i.tradingSymbol === nextSymbol);
    setLegs((prev) =>
      prev.map((l) =>
        l.id === leg.id
          ? {
              ...l,
              tradingSymbol: nextSymbol,
              strike: matched?.strike ?? l.strike,
              optionType: matched?.optionType ?? inferOptionTypeFromSymbol(nextSymbol),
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

  const selectLegInstrument = (leg: DraftLeg, inst: Instrument) => {
    setOpenPickerLegId(null);
    setPickerSearch('');
    void handleLegSymbolChange(leg, inst.tradingSymbol);
  };

  const resolveLegOptionType = (leg: DraftLeg): 'CE' | 'PE' => {
    const matched = chainInstruments.find((i) => i.tradingSymbol === leg.tradingSymbol);
    return matched?.optionType ?? leg.optionType ?? inferOptionTypeFromSymbol(leg.tradingSymbol);
  };

  const resolveLegStrike = (leg: DraftLeg): number | undefined => {
    const matched = chainInstruments.find((i) => i.tradingSymbol === leg.tradingSymbol);
    return matched?.strike ?? leg.strike;
  };

  const stepLegStrike = (leg: DraftLeg, delta: -1 | 1) => {
    if (strikeRows.length === 0) return;
    const optType = resolveLegOptionType(leg);
    const curStrike = resolveLegStrike(leg) ?? activeChain?.atmStrike;
    let idx = strikeRows.findIndex((r) => r.strike === curStrike);
    if (idx < 0 && curStrike != null) {
      idx = strikeRows.reduce(
        (bestIdx, r, i) =>
          Math.abs(r.strike - curStrike) < Math.abs(strikeRows[bestIdx].strike - curStrike) ? i : bestIdx,
        0,
      );
    }
    const nextIdx = Math.max(0, Math.min(strikeRows.length - 1, idx + delta));
    const targetRow = strikeRows[nextIdx];
    const targetInst = optType === 'CE' ? (targetRow?.ce ?? targetRow?.pe) : (targetRow?.pe ?? targetRow?.ce);
    if (targetInst && targetInst.tradingSymbol !== leg.tradingSymbol) {
      void handleLegSymbolChange(leg, targetInst.tradingSymbol);
    }
  };

  const toggleLegOptionType = (leg: DraftLeg, nextType: 'CE' | 'PE') => {
    const curType = resolveLegOptionType(leg);
    if (curType === nextType) return;
    const curStrike = resolveLegStrike(leg);
    const row =
      strikeRows.find((r) => r.strike === curStrike) ??
      strikeRows.find((r) => r.strike === activeChain?.atmStrike) ??
      strikeRows[0];
    const targetInst = nextType === 'CE' ? row?.ce : row?.pe;
    if (targetInst) {
      void handleLegSymbolChange(leg, targetInst.tradingSymbol);
    }
  };

  const handleToggleBuilder = () => {
    setBuilderOpen((prev) => {
      const next = !prev;
      if (next) {
        warnIfDuplicates(legs);
      }
      return next;
    });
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
      const res = await fetch('/api/v1/buckets', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          sequential,
          barrierMode,
          priceTrigger,
          legs: legs.map((l) => ({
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
  const hasFinishedBuckets = buckets.some((b) => b.status !== 'RUNNING' && b.status !== 'WAITING_TRIGGER');
  const triggerSpotQuote = findIndexQuote(indices, triggerUnderlying);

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
        <div className="basket-builder">
          <div className="basket-index-bar">
            <select
              className="exit-seq-select"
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

            <select
              className="exit-seq-select"
              aria-label="Option Expiry"
              value={selectedExpiry}
              onChange={(e) => {
                setSelectedExpiry(e.target.value);
                setOpenPickerLegId(null);
              }}
            >
              {expiries.length === 0 ? (
                <option value="">Nearest Expiry</option>
              ) : (
                expiries.map((exp) => (
                  <option key={exp} value={exp}>
                    {formatExpiryOption(exp)}
                  </option>
                ))
              )}
            </select>

            <div className="basket-atm-box">
              <span className="summary-sub">ATM</span>
              <input
                type="number"
                className="basket-atm-input num"
                step={activeChain?.strikeStep ?? currentInfo?.strikeStep ?? 50}
                aria-label="ATM Strike"
                value={atmInput}
                onChange={(e) => setAtmInput(e.target.value)}
              />
              <span className="summary-sub">
                {loadingChain ? 'Loading...' : `±20 strikes (${strikeRows.length})`}
              </span>
            </div>

            <div className="basket-quick-actions">
              <button type="button" className="btn" onClick={addLeg}>
                + Add Leg
              </button>
            </div>
          </div>

          <div className="basket-rows">
            {legs.map((leg) => {
              const isBuy = leg.side === 'BUY';
              const legOptType = resolveLegOptionType(leg);
              const legStrike = resolveLegStrike(leg);
              const isPickerOpen = openPickerLegId === leg.id;
              const q = quotesBySymbol[leg.tradingSymbol];
              const ltpPx = q?.ltp != null && q.ltp > 0 ? q.ltp : null;
              const bookPx = q ? (isBuy ? q.bestAsk : q.bestBid) : null;
              const showBook = bookPx != null && bookPx > 0 && bookPx !== ltpPx;
              const tooltip = q
                ? `LTP ${formatPrice(q.ltp)} / Bid ${formatPrice(q.bestBid)} / Ask ${formatPrice(q.bestAsk)} — Click to fill`
                : '';

              return (
                <div key={leg.id} className="basket-row">
                  <button
                    type="button"
                    className={`side-pill ${isBuy ? 'buy' : 'sell'}`}
                    title="Click to toggle Buy / Sell"
                    onClick={() => handleLegSideToggle(leg)}
                  >
                    {isBuy ? 'B' : 'S'}
                  </button>

                  <div
                    className="strike-picker-wrap"
                    ref={isPickerOpen ? pickerContainerRef : undefined}
                  >
                    <button
                      type="button"
                      className="strike-step-btn"
                      title="Previous strike"
                      aria-label="Step strike down"
                      disabled={strikeRows.length === 0 || legStrike === strikeRows[0]?.strike}
                      onClick={() => stepLegStrike(leg, -1)}
                    >
                      −
                    </button>
                    <button
                      type="button"
                      className="strike-picker-btn num"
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
                      className="strike-step-btn"
                      title="Next strike"
                      aria-label="Step strike up"
                      disabled={
                        strikeRows.length === 0 ||
                        legStrike === strikeRows[strikeRows.length - 1]?.strike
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
                              const isAtm = row.strike === activeChain?.atmStrike;
                              const isCurrentStrike = row.strike === legStrike;
                              const ceActive = row.ce?.tradingSymbol === leg.tradingSymbol;
                              const peActive = row.pe?.tradingSymbol === leg.tradingSymbol;
                              const centerInst =
                                legOptType === 'CE' ? (row.ce ?? row.pe) : (row.pe ?? row.ce);
                              return (
                                <div
                                  key={row.strike}
                                  ref={isCurrentStrike || (!legStrike && isAtm) ? activeStrikeRowRef : undefined}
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
                                    onClick={() => centerInst && selectLegInstrument(leg, centerInst)}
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

                  <div className="opt-type-toggle" role="group" aria-label="Option Type">
                    <button
                      type="button"
                      className={`opt-type-btn ${legOptType === 'CE' ? 'active ce' : ''}`}
                      onClick={() => toggleLegOptionType(leg, 'CE')}
                    >
                      CE
                    </button>
                    <button
                      type="button"
                      className={`opt-type-btn ${legOptType === 'PE' ? 'active pe' : ''}`}
                      onClick={() => toggleLegOptionType(leg, 'PE')}
                    >
                      PE
                    </button>
                  </div>

                  <button
                    type="button"
                    className={`product-tag ${leg.product} product-toggle`}
                    title="Click to toggle NRML / MIS"
                    onClick={() =>
                      updateLeg(leg.id, 'product', leg.product === 'NRML' ? 'MIS' : 'NRML')
                    }
                  >
                    {leg.product}
                  </button>

                  <div className="basket-num-group">
                    <span className="summary-sub">Lots</span>
                    <input
                      type="number"
                      min={1}
                      className="basket-num-input num"
                      style={{ width: 64 }}
                      aria-label="Lots"
                      value={leg.lots}
                      onChange={(e) => updateLeg(leg.id, 'lots', Number(e.target.value))}
                    />
                  </div>

                  <div className="basket-num-group">
                    <span className="summary-sub">₹</span>
                    <input
                      type="number"
                      step="0.05"
                      min="0.05"
                      className="basket-num-input num"
                      style={{ width: 84 }}
                      aria-label="Limit Price"
                      value={leg.desiredLimitPrice}
                      onChange={(e) => updateLeg(leg.id, 'desiredLimitPrice', e.target.value)}
                    />
                  </div>

                  <div className="basket-quote-pills">
                    {ltpPx != null && (
                      <button
                        type="button"
                        className="quote-fill-btn num"
                        title={tooltip}
                        onClick={() => applyQuotePriceForLeg(leg.id, leg.side, q, ltpPx)}
                      >
                        LTP {formatPrice(ltpPx)}
                      </button>
                    )}
                    {showBook && (
                      <button
                        type="button"
                        className="quote-fill-btn num"
                        title={tooltip}
                        onClick={() => applyQuotePriceForLeg(leg.id, leg.side, q, bookPx)}
                      >
                        {isBuy ? 'Ask' : 'Bid'} {formatPrice(bookPx)}
                      </button>
                    )}
                  </div>

                  <button
                    type="button"
                    className="basket-remove-btn"
                    disabled={legs.length <= 1}
                    aria-label="Remove leg"
                    onClick={() => removeLeg(leg.id)}
                  >
                    ×
                  </button>
                </div>
              );
            })}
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

          <div className="basket-footer">
            <div className="basket-footer-options">
              <label className="one-click-toggle">
                <input
                  type="checkbox"
                  checked={sequential}
                  onChange={(e) => setSequential(e.target.checked)}
                />
                <span>Hedged Sequence (Buys → Sells)</span>
              </label>

              <label className="one-click-toggle">
                <input
                  type="checkbox"
                  checked={triggerEnabled}
                  onChange={(e) => handleToggleTrigger(e.target.checked)}
                />
                <span>Price Trigger</span>
              </label>

              {sequential && (
                <select
                  className="exit-seq-select"
                  aria-label="Bucket Barrier Mode"
                  value={barrierMode}
                  onChange={(e) => setBarrierMode(e.target.value as BucketBarrierMode)}
                >
                  <option value="BUCKET_BARRIER">All Buys → All Sells</option>
                  <option value="PAIRED_BY_OPTION_TYPE">Pair CE / PE</option>
                </select>
              )}

              {preview && (
                <span className="wave-preview-pill">
                  {previewLoading ? 'Updating waves...' : preview.summary}
                </span>
              )}
            </div>

            <button
              type="button"
              className="btn btn-blue"
              disabled={submitting || legs.some((l) => l.lots <= 0 || Number(l.desiredLimitPrice) <= 0)}
              onClick={handleSubmitBucket}
            >
              {triggerEnabled
                ? submitting
                  ? 'Arming...'
                  : 'Arm Basket'
                : submitting
                  ? 'Placing...'
                  : 'Place Basket'}
            </button>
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
                      <button
                        type="button"
                        className="btn btn-blue"
                        onClick={() => handleTriggerNow(bucket.bucketId)}
                      >
                        Execute Now
                      </button>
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

                      {wave.legs.map((slice) => (
                        <div key={slice.waveLegId} className="wave-slice-row">
                          <div className="chaser-main">
                            <span className={slice.side === 'BUY' ? 'buy-qty' : 'sell-qty'}>
                              {slice.side}
                            </span>
                            <span className="chaser-symbol">{slice.tradingSymbol}</span>
                            <span className="num">
                              {slice.lots}L ({slice.filledQty}/{slice.quantity})
                            </span>
                            <span className="num">@ {formatPrice(slice.limitPrice)}</span>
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
                            {slice.status === 'SUBMITTED' && (
                              <button
                                type="button"
                                className="btn btn-orange"
                                onClick={() => handleChaseLeg(bucket.bucketId, slice.waveLegId)}
                              >
                                Chase Now
                              </button>
                            )}
                          </div>
                        </div>
                      ))}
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
