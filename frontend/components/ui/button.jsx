import Link from "next/link";

const base =
  "inline-flex items-center justify-center gap-2 rounded-full font-medium transition-colors duration-200";

const variants = {
  primary:
    "bg-accent text-on-accent shadow-[inset_0_1px_0_rgba(255,255,255,0.12)] hover:bg-accent-hover",
  secondary:
    "border border-secondary-border bg-secondary-wash text-secondary hover:border-secondary hover:bg-secondary-wash-hover hover:text-secondary-hover-fg",
  ghost:
    "border border-line bg-transparent text-fg hover:border-line-strong hover:bg-panel-2",
};

const sizes = {
  md: "px-5 py-2.5 text-[15px]",
  lg: "px-7 py-3.5 text-[15.5px]",
};

export function Button(props) {
  const { variant = "primary", size = "md", className = "", children } = props;
  const classes = `${base} ${variants[variant]} ${sizes[size]} ${className}`;

  if ("href" in props && props.href) {
    return (
      <Link
        href={props.href}
        className={classes}
        target={props.target}
        rel={props.rel}
      >
        {children}
      </Link>
    );
  }

  const { href: _href, variant: _v, size: _s, className: _c, children: _ch, ...rest } = props;
  return (
    <button type={rest.type ?? "button"} className={classes} {...rest}>
      {children}
    </button>
  );
}
