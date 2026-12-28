import * as React from "react";
import { Play } from "lucide-react";
import Markdown from "~/components/markdown/markdown";
import { IntelligentUiPart } from "./intelligent-ui-part";
import { extractDomain, parseRichBlocks, type RichBlock } from "./rich-content-parser";

export { parseRichBlocks };
export type { RichBlock };

function MediaCardView({
  block,
  onClickCitation,
}: {
  block: Extract<RichBlock, { type: "media-card" }>;
  onClickCitation?: (id: string) => void;
}) {
  const [imgFailed, setImgFailed] = React.useState(false);
  const showImg = Boolean(block.img) && !imgFailed;
  const isWide = block.ratio === "16:9";
  const aspectClass =
    block.ratio === "2:3"
      ? "aspect-[2/3]"
      : block.ratio === "1:1"
        ? "aspect-square"
        : block.ratio === "16:9"
          ? "aspect-video"
          : "aspect-[4/3]";
  const showFooterSource =
    Boolean(block.source) && !block.body.toLowerCase().includes(`citation,${block.source.toLowerCase()}`);

  return (
    <div className={isWide ? "rikka-glass-card my-3 p-3.5" : "my-3 py-1"}>
      <div className={isWide ? "flex flex-col gap-3" : "flex items-start gap-4"}>
        {showImg && (
          <div
            className={
              isWide
                ? `w-full overflow-hidden rounded-xl bg-muted/30 ${aspectClass}`
                : `w-32 shrink-0 overflow-hidden rounded-xl border border-border/60 bg-muted/30 ${aspectClass}`
            }
          >
            <img
              src={block.img}
              alt={block.title || "media"}
              loading="lazy"
              referrerPolicy="no-referrer"
              onError={() => setImgFailed(true)}
              className="!my-0 h-full w-full !rounded-none !border-0 object-cover"
            />
          </div>
        )}
        <div className="min-w-0 flex-1 space-y-1.5">
          {block.title &&
            (block.href ? (
              <a
                href={block.href}
                target="_blank"
                rel="noopener noreferrer"
                className="block text-base font-semibold text-foreground underline decoration-dotted underline-offset-4 hover:text-primary"
              >
                {block.title}
              </a>
            ) : (
              <div className="text-base font-semibold text-foreground">{block.title}</div>
            ))}
          {block.subtitle && <div className="text-xs text-muted-foreground">{block.subtitle}</div>}
          {block.body && (
            <div className="text-sm">
              <Markdown content={block.body} onClickCitation={onClickCitation} allowCodePreview={false} />
            </div>
          )}
          {showFooterSource && (
            <div className="pt-1">
              <a
                href={block.href || `https://${block.source}`}
                target="_blank"
                rel="noopener noreferrer"
                className="rikka-source-pill"
              >
                {block.source}
              </a>
            </div>
          )}
        </div>
      </div>
    </div>
  );
}

function VideoCardView({ block }: { block: Extract<RichBlock, { type: "video-card" }> }) {
  const [thumbFailed, setThumbFailed] = React.useState(false);
  return (
    <a
      href={block.url}
      target="_blank"
      rel="noopener noreferrer"
      className="rikka-glass-card group my-3 block overflow-hidden no-underline transition-transform hover:scale-[1.005]"
    >
      <div className="relative aspect-video w-full overflow-hidden bg-slate-900/70">
        {block.thumb && !thumbFailed && (
          <img
            src={block.thumb}
            alt={block.title}
            loading="lazy"
            referrerPolicy="no-referrer"
            onError={() => setThumbFailed(true)}
            className="!my-0 h-full w-full !rounded-none !border-0 object-cover"
          />
        )}
        <div className="absolute inset-0 flex items-center justify-center bg-black/25">
          <div className="flex size-12 items-center justify-center rounded-full border border-white/50 bg-black/55 text-white backdrop-blur-md transition-transform group-hover:scale-110">
            <Play className="ml-0.5 size-5 fill-current" />
          </div>
        </div>
        {block.source && (
          <span className="absolute right-2.5 top-2.5 rounded-full border border-white/20 bg-black/55 px-2.5 py-0.5 text-[11px] font-medium text-white backdrop-blur-md">
            {block.source}
          </span>
        )}
      </div>
      <div className="p-3">
        <div className="line-clamp-2 text-sm font-semibold text-foreground">{block.title}</div>
        <div className="mt-0.5 text-xs text-muted-foreground">{extractDomain(block.url) || block.source}</div>
      </div>
    </a>
  );
}

export function RichContentPart({
  text,
  isAnimating = false,
  onClickCitation,
}: {
  text: string;
  isAnimating?: boolean;
  onClickCitation?: (id: string) => void;
}) {
  const blocks = React.useMemo(() => parseRichBlocks(text, isAnimating), [text, isAnimating]);

  if (blocks.length === 1 && blocks[0].type === "markdown") {
    return (
      <div data-part="text">
        <Markdown content={blocks[0].text} isAnimating={isAnimating} onClickCitation={onClickCitation} />
      </div>
    );
  }

  return (
    <div data-part="text" className="space-y-3">
      {blocks.map((block, index) => {
        switch (block.type) {
          case "markdown":
            return (
              <Markdown
                key={`md-${index}`}
                content={block.text}
                isAnimating={isAnimating}
                onClickCitation={onClickCitation}
              />
            );
          case "widget":
            return <IntelligentUiPart key={`ui-${index}`} source={block.html} done={block.complete} />;
          case "kpi-grid":
            return (
              <div key={`kpi-${index}`} className="grid grid-cols-2 gap-2.5 my-2">
                {block.items.map((kpi, i) => (
                  <div key={i} className="rikka-glass-card p-3">
                    {kpi.label && <div className="text-xs text-muted-foreground">{kpi.label}</div>}
                    <div className="mt-1 text-lg font-bold tabular-nums text-foreground">{kpi.value}</div>
                    {kpi.sub && <div className="mt-0.5 text-[11.5px] text-muted-foreground">{kpi.sub}</div>}
                  </div>
                ))}
              </div>
            );
          case "media-card":
            return <MediaCardView key={`mc-${index}`} block={block} onClickCitation={onClickCitation} />;
          case "gallery":
            return (
              <div key={`gal-${index}`} className="flex gap-3 overflow-x-auto pb-1 snap-x">
                {block.photos.map((photo, i) => (
                  <figure
                    key={i}
                    className="rikka-glass-card w-56 shrink-0 snap-start overflow-hidden"
                  >
                    <div className="aspect-[4/3] w-full overflow-hidden bg-muted/30">
                      <img
                        src={photo.src}
                        alt={photo.caption || "photo"}
                        loading="lazy"
                        referrerPolicy="no-referrer"
                        className="!my-0 h-full w-full !rounded-none !border-0 object-cover"
                      />
                    </div>
                    {(photo.caption || photo.source) && (
                      <figcaption className="p-2.5">
                        {photo.caption && (
                          <div className="line-clamp-2 text-xs text-foreground">{photo.caption}</div>
                        )}
                        {photo.source && (
                          <div className="mt-0.5 text-[11px] text-muted-foreground">{photo.source}</div>
                        )}
                      </figcaption>
                    )}
                  </figure>
                ))}
              </div>
            );
          case "link-card":
            return (
              <a
                key={`lc-${index}`}
                href={block.url}
                target="_blank"
                rel="noopener noreferrer"
                className="rikka-glass-card my-2 flex items-center gap-3 p-3 no-underline transition-colors hover:border-primary/40"
              >
                <div className="min-w-0 flex-1">
                  <div className="text-[11px] text-muted-foreground">{extractDomain(block.url)}</div>
                  <div className="mt-0.5 line-clamp-2 text-sm font-semibold text-foreground">{block.title}</div>
                  {block.desc && (
                    <div className="mt-0.5 line-clamp-2 text-xs text-muted-foreground">{block.desc}</div>
                  )}
                </div>
                {block.img && (
                  <img
                    src={block.img}
                    alt={block.title}
                    loading="lazy"
                    referrerPolicy="no-referrer"
                    className="!my-0 size-16 shrink-0 rounded-lg !border-0 object-cover"
                  />
                )}
              </a>
            );
          case "video-card":
            return <VideoCardView key={`vc-${index}`} block={block} />;
        }
      })}
    </div>
  );
}
